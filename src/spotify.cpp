#include "spotify.h"
#include "online.h"
#include "source.h"
#include "tagcleanup.h"
#include <QDateTime>
#include <QJsonArray>
#include <QJsonDocument>
#include <QJsonObject>
#include <QNetworkCookieJar>
#include <QNetworkRequest>
#include <QRegularExpression>
#include <QUrlQuery>
#include <algorithm>
#include <cmath>
#include <utility>
#include <openssl/hmac.h>
#include <openssl/sha.h>

namespace SpotifyMatcher {

namespace {
const QStringList kJoinWords = {"feat", "ft", "featuring", "with", "mit", "x", "and", "und", "vs"};
const QStringList kForbiddenWords = {
    "bassboosted", "remix", "remastered", "remaster", "reverb", "bassboost", "live",
    "acoustic", "8daudio", "concert", "acapella", "slowed", "instrumental", "cover", "karaoke"};

QStringList tokenize(const QString &slug) {
  return slug.split(' ', Qt::SkipEmptyParts);
}

QString basedSort(const QString &a, const QString &b) {
  QStringList wa = tokenize(a);
  const QStringList wb = tokenize(b);
  QStringList out;
  out.reserve(wa.size());
  for (const auto &w : wb) {
    const int idx = wa.indexOf(w);
    if (idx >= 0) out << wa.takeAt(idx);
  }
  std::sort(wa.begin(), wa.end());
  out << wa;
  return out.join(' ');
}

QString stripJoinWords(const QString &slug) {
  QStringList out;
  for (const auto &w : tokenize(slug)) {
    if (!kJoinWords.contains(w)) out << w;
  }
  return out.join(' ');
}

bool containsArtistSlug(const QString &haystack, const QString &needle) {
  const QStringList nTokens = tokenize(needle);
  if (nTokens.isEmpty() || haystack.isEmpty()) return false;
  const QStringList hTokens = tokenize(haystack);
  if (nTokens.size() > hTokens.size()) return false;
  for (int i = 0; i <= hTokens.size() - nTokens.size(); ++i) {
    bool match = true;
    for (int j = 0; j < nTokens.size(); ++j) {
      if (hTokens[i + j] != nTokens[j]) { match = false; break; }
    }
    if (match) return true;
  }
  return false;
}
} // namespace

QString slugify(const QString &input) {
  QString s = input.normalized(QString::NormalizationForm_KD).toLower();
  QString out;
  out.reserve(s.size());
  bool prevSpace = true;
  for (const QChar c : s) {
    if (c.category() == QChar::Mark_NonSpacing) continue;
    if (c.isLetterOrNumber()) {
      out.append(c);
      prevSpace = false;
    } else if (!prevSpace) {
      out.append(' ');
      prevSpace = true;
    }
  }
  return out.trimmed();
}

double ratio(const QString &a, const QString &b) {
  if (a.isEmpty() && b.isEmpty()) return 100.0;
  if (a.isEmpty() || b.isEmpty()) return 0.0;
  const int n = int(a.size()), m = int(b.size());
  QVector<int> prev(m + 1), cur(m + 1);
  for (int j = 0; j <= m; ++j) prev[j] = j;
  for (int i = 1; i <= n; ++i) {
    cur[0] = i;
    for (int j = 1; j <= m; ++j) {
      const int cost = (a[i - 1] == b[j - 1]) ? 0 : 1;
      cur[j] = std::min({prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + cost});
    }
    std::swap(prev, cur);
  }
  const int dist = prev[m];
  const int total = n + m;
  return std::max(0.0, 100.0 * (1.0 - double(dist) / double(std::max(1, total / 2))));
}

double scoreCandidate(const Target &target, const Candidate &cand, bool isrcMatch) {
  const QString songSlug = slugify(target.title);
  const QString candSlug = slugify(cleanSongTitle(cand.title));
  const QString candRawSlug = slugify(cand.title);
  if (songSlug.isEmpty() || candSlug.isEmpty()) return -1.0;

  // hard gate: candidate must share at least one word with target title
  const QStringList songWords = tokenize(songSlug);
  const QStringList candWords = tokenize(candSlug);
  bool hasCommon = false;
  for (const auto &w : songWords) {
    if (candWords.contains(w)) { hasCommon = true; break; }
  }
  if (!hasCommon) return -1.0;

  // title score using word-order-insensitive alignment
  double nameMatch = ratio(basedSort(songSlug, candSlug), basedSort(candSlug, songSlug));
  const QString primaryArtist = !target.artists.isEmpty() ? target.artists.first() : target.artist;
  const QString mainArtistSlug = slugify(primaryArtist);
  const QString uploaderSlug = slugify(QString(cand.uploader).remove(QRegularExpression(R"(\s*-\s*Topic$)", QRegularExpression::CaseInsensitiveOption)));

  if (nameMatch <= 75.0 && !mainArtistSlug.isEmpty()) {
    const QString combinedSong = slugify(primaryArtist + " " + target.title);
    const QString combinedCand = slugify(cand.uploader + " " + cand.title);
    nameMatch = std::max(nameMatch, ratio(basedSort(combinedSong, combinedCand), basedSort(combinedCand, combinedSong)));
  }

  // penalize unwanted variants unless the target spotify track itself asks for them
  const QStringList candRawWords = tokenize(candRawSlug);
  for (const auto &word : kForbiddenWords) {
    if (candRawWords.contains(word) && !songWords.contains(word)) nameMatch -= 15.0;
  }

  // artist score handling topic channels and artists embedded in video titles
  double artistMatch = 100.0;
  if (!mainArtistSlug.isEmpty()) {
    const QString cleanMain = stripJoinWords(mainArtistSlug);
    const QString cleanUp = stripJoinWords(uploaderSlug);
    if (!cleanMain.isEmpty()) {
      artistMatch = ratio(basedSort(cleanMain, cleanUp), basedSort(cleanUp, cleanMain));
      if (artistMatch < 70.0 && containsArtistSlug(candRawSlug, cleanMain)) artistMatch = std::max(artistMatch, 85.0);
    }
    if (!target.artists.isEmpty() && target.artists.size() > 1) {
      double extraSum = 0.0;
      for (const auto &art : target.artists) {
        const QString aSlug = stripJoinWords(slugify(art));
        if (aSlug.isEmpty()) continue;
        double s = ratio(basedSort(aSlug, cleanUp), basedSort(cleanUp, aSlug));
        if (containsArtistSlug(candRawSlug, aSlug) || containsArtistSlug(cleanUp, aSlug)) s = std::max(s, 90.0);
        extraSum += s;
      }
      artistMatch = std::max(artistMatch, (artistMatch + extraSum / double(target.artists.size())) * 0.5);
    }
  }

  if (nameMatch <= 60.0 || artistMatch < 70.0) return -1.0;

  double avg = (nameMatch + artistMatch) * 0.5;
  if (cand.verified) avg = std::min(100.0, avg + 4.0);

  // exponential duration decay matches spotdl: 0s=100, 3s=74, 7s=50, 14s=25
  if (target.durationSec > 1.0) {
    if (cand.durationSec <= 1.0) {
      if (!isrcMatch) avg -= 15.0;
    } else {
      const double timeMatch = 100.0 * std::exp(-0.1 * std::abs(target.durationSec - cand.durationSec));
      if (timeMatch < 25.0) return -1.0;
      if (timeMatch < 50.0 && avg < 75.0) return -1.0;
      if (!isrcMatch && avg <= 85.0) avg = (avg + timeMatch) * 0.5;
    }
  }

  if (target.explicitState >= 0 && cand.explicitState >= 0 && target.explicitState != cand.explicitState)
    avg -= 5.0;

  return avg;
}

int pickBest(const Target &target, const QVector<Candidate> &candidates, bool isrcMatch) {
  if (candidates.isEmpty()) return -1;
  QVector<QPair<int, double>> scored;
  scored.reserve(candidates.size());
  double bestScore = -1.0;

  for (int i = 0; i < candidates.size(); ++i) {
    const double s = scoreCandidate(target, candidates[i], isrcMatch);
    if (s < 0.0) continue;
    scored.append({i, s});
    if (s > bestScore) bestScore = s;
  }
  if (scored.isEmpty()) return -1;

  // break close ties within 8 points using upload popularity
  qint64 minViews = std::numeric_limits<qint64>::max(), maxViews = 0;
  QVector<QPair<int, double>> finalists;
  for (const auto &entry : scored) {
    if (bestScore - entry.second <= 8.0) {
      finalists.append(entry);
      const qint64 v = std::max<qint64>(0, candidates[entry.first].viewCount);
      minViews = std::min(minViews, v);
      maxViews = std::max(maxViews, v);
    }
  }

  int bestIdx = finalists.first().first;
  double finalBest = -1e9;
  for (const auto &entry : finalists) {
    double total = entry.second;
    if (maxViews > minViews) {
      const double v = double(std::max<qint64>(0, candidates[entry.first].viewCount) - minViews) /
                       double(maxViews - minViews);
      total += v * 15.0;
    }
    if (total > finalBest) {
      finalBest = total;
      bestIdx = entry.first;
    }
  }
  return bestIdx;
}

} // namespace SpotifyMatcher

namespace {
constexpr qint64 kMaxSpotifyResponseBytes = 12 * 1024 * 1024;
const char *kBrowserUa =
    "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36";

struct TotpSecretEntry {
  int version;
  QString secret;
};

QVector<TotpSecretEntry> fallbackTotpSecrets() {
  return {
      {61, QStringLiteral(",7/*F(\"rLJ2oxaKL^f+E1xvP@N")},
      {60, QStringLiteral("OmE{ZA.J^\":0FG\\Uz?[@WW")},
      {59, QStringLiteral("{iOFn;Olf+}s;e~_@\"1")},
  };
}

QString generateSpotifyTotp(const QString &secretStr, qint64 timestampMs) {
  QByteArray decimalDigits;
  for (int i = 0; i < secretStr.size(); ++i) {
    const int xored = int(secretStr[i].unicode()) ^ ((i % 33) + 9);
    decimalDigits.append(QByteArray::number(xored));
  }
  const uint64_t counter = uint64_t(std::max<qint64>(0, timestampMs) / 30000LL);
  unsigned char counterBytes[8];
  for (int i = 7; i >= 0; --i) counterBytes[i] = static_cast<unsigned char>((counter >> ((7 - i) * 8)) & 0xFF);

  unsigned char digest[EVP_MAX_MD_SIZE];
  unsigned int digestLen = 0;
  HMAC(EVP_sha1(), decimalDigits.constData(), int(decimalDigits.size()),
       counterBytes, sizeof(counterBytes), digest, &digestLen);
  if (digestLen < 20) return {};
  const int offset = digest[digestLen - 1] & 0x0F;
  const uint32_t code = ((uint32_t(digest[offset] & 0x7F) << 24) |
                         (uint32_t(digest[offset + 1]) << 16) |
                         (uint32_t(digest[offset + 2]) << 8) |
                         uint32_t(digest[offset + 3])) % 1000000U;
  return QString("%1").arg(code, 6, 10, QLatin1Char('0'));
}

QString unescapeJsString(const QString &raw) {
  QString out;
  out.reserve(raw.size());
  for (int i = 0; i < raw.size(); ++i) {
    if (raw[i] == '\\' && i + 1 < raw.size()) {
      const QChar next = raw[++i];
      if (next == '\\') out.append('\\');
      else if (next == '"') out.append('"');
      else if (next == '\'') out.append('\'');
      else if (next == 'n') out.append('\n');
      else if (next == 'r') out.append('\r');
      else if (next == 't') out.append('\t');
      else if (next == 'x' && i + 2 < raw.size()) {
        bool ok = false;
        const uint code = raw.mid(i + 1, 2).toUInt(&ok, 16);
        if (ok) { out.append(QChar(code)); i += 2; }
        else out.append(next);
      } else if (next == 'u' && i + 4 < raw.size()) {
        bool ok = false;
        const uint code = raw.mid(i + 1, 4).toUInt(&ok, 16);
        if (ok) { out.append(QChar(code)); i += 4; }
        else out.append(next);
      } else {
        out.append(next);
      }
    } else {
      out.append(raw[i]);
    }
  }
  return out;
}

QString largestImageUrl(const QJsonArray &sources) {
  QString best;
  int bestW = -1;
  for (const auto &v : sources) {
    const auto obj = v.toObject();
    const QString u = obj.value("url").toString();
    const int w = obj.value("width").toInt();
    if (!u.isEmpty() && w >= bestW) {
      bestW = w;
      best = u;
    }
  }
  return best;
}

QVariantMap makeSpotifyRow(int position, const QString &id, const QString &title, const QStringList &artists,
                           const QString &album, double durationSec, const QString &cover, int explicitState = -1,
                           int trackNumber = 0, int discNumber = 0, int year = 0) {
  const QString artistJoined = artists.isEmpty() ? QStringLiteral("Unknown artist") : artists.join(", ");
  const QString url = id.isEmpty() ? QString() : QStringLiteral("https://open.spotify.com/track/") + id;
  const bool selectable = !id.isEmpty() && !title.trimmed().isEmpty() && durationSec >= 0.0;
  const QString key = QString::number(position) + ":" + (id.isEmpty() ? QString::number(position) : id);
  return {
      {"key", key},
      {"id", id},
      {"provider", "spotify"},
      {"title", title.trimmed().isEmpty() ? QStringLiteral("Unavailable track") : title.trimmed()},
      {"uploader", artistJoined},
      {"artist", artistJoined},
      {"artists", artists},
      {"album", album},
      {"albumArtist", artists.isEmpty() ? QString() : artists.first()},
      {"trackNumber", trackNumber},
      {"discNumber", discNumber},
      {"year", year},
      {"duration", durationSec},
      {"explicit", explicitState},
      {"thumbnail", cover},
      {"thumbnailCandidates", cover.isEmpty() ? QStringList{} : QStringList{cover}},
      {"webpage_url", url},
      {"spotifyUrl", url},
      {"overrideUrl", ""},
      {"position", position},
      {"selectable", selectable},
      {"reason", selectable ? QString() : QStringLiteral("Unavailable track")},
  };
}
} // namespace

QVariantMap SpotifyImporter::parseUrl(const QString &input) {
  const QString trimmed = input.trimmed();
  if (trimmed.isEmpty()) return {};

  // spotify:playlist:<id> / spotify:album:<id> / spotify:track:<id>
  static const QRegularExpression uriRx(R"(^spotify:(playlist|album|track):([A-Za-z0-9]{22})$)",
                                        QRegularExpression::CaseInsensitiveOption);
  if (const auto m = uriRx.match(trimmed); m.hasMatch()) {
    const QString kind = m.captured(1).toLower();
    const QString id = m.captured(2);
    return {{"kind", kind}, {"id", id}, {"url", QString("https://open.spotify.com/%1/%2").arg(kind, id)}};
  }

  const QUrl u(trimmed);
  if (!u.isValid() || !u.userInfo().isEmpty() || (u.scheme() != "http" && u.scheme() != "https")) return {};
  const QString host = u.host().toLower();
  if (host == "spotify.link" || host == "spoti.fi") {
    return {{"kind", "short"}, {"id", ""}, {"url", trimmed}};
  }
  if (host != "open.spotify.com" && host != "play.spotify.com") return {};

  // strip optional /intl-xx/ or /embed/ prefix
  static const QRegularExpression pathRx(
      R"(^/(?:intl-[A-Za-z0-9-]+/)?(?:embed/)?(playlist|album|track)/([A-Za-z0-9]{22})(?:/.*)?$)",
      QRegularExpression::CaseInsensitiveOption);
  if (const auto m = pathRx.match(u.path()); m.hasMatch()) {
    const QString kind = m.captured(1).toLower();
    const QString id = m.captured(2);
    return {{"kind", kind}, {"id", id}, {"url", QString("https://open.spotify.com/%1/%2").arg(kind, id)}};
  }
  return {};
}

QVariantMap SpotifyImporter::parseEmbedHtml(const QByteArray &html, const QString &kind, const QString &id) {
  static const QRegularExpression nextDataRx(
      R"(<script\s+id="__NEXT_DATA__"\s+type="application/json"[^>]*>(.*?)</script>)",
      QRegularExpression::DotMatchesEverythingOption);
  const auto match = nextDataRx.match(QString::fromUtf8(html));
  if (!match.hasMatch()) return {{"error", "Spotify embed data was not found"}};

  const QJsonDocument doc = QJsonDocument::fromJson(match.captured(1).toUtf8());
  const QJsonObject entity = doc.object()
                                 .value("props").toObject()
                                 .value("pageProps").toObject()
                                 .value("state").toObject()
                                 .value("data").toObject()
                                 .value("entity").toObject();
  if (entity.isEmpty()) return {{"error", "This Spotify link is private or unavailable"}};

  const QString name = entity.value("name").toString(entity.value("title").toString());
  const QString owner = entity.value("subtitle").toString();
  QString cover = largestImageUrl(entity.value("coverArt").toObject().value("sources").toArray());
  if (cover.isEmpty()) cover = largestImageUrl(entity.value("visualIdentity").toObject().value("image").toArray());

  QVariantList tracks;
  if (kind == "track") {
    QStringList artists;
    for (const auto &v : entity.value("artists").toArray()) {
      const QString a = v.toObject().value("name").toString().trimmed();
      if (!a.isEmpty()) artists << a;
    }
    const double durSec = entity.value("duration").toDouble() / 1000.0;
    const int exp = entity.contains("isExplicit") ? (entity.value("isExplicit").toBool() ? 1 : 0) : -1;
    const QString yearStr = entity.value("releaseDate").toObject().value("isoString").toString().left(4);
    tracks << makeSpotifyRow(1, id, name, artists, QString(), durSec, cover, exp, 1, 1, yearStr.toInt());
  } else {
    const QJsonArray list = entity.value("trackList").toArray();
    const QString albumName = (kind == "album") ? name : QString();
    const int albumYear = entity.value("releaseDate").toObject().value("isoString").toString().left(4).toInt();
    int pos = 0;
    for (const auto &v : list) {
      const QJsonObject item = v.toObject();
      const QString uri = item.value("uri").toString();
      if (!uri.startsWith("spotify:track:")) continue;
      const QString tid = uri.section(':', 2, 2);
      const QString tTitle = item.value("title").toString();
      const QString subtitle = item.value("subtitle").toString();
      QStringList artists;
      for (const auto &part : subtitle.split(',', Qt::SkipEmptyParts)) {
        const QString clean = part.trimmed();
        if (!clean.isEmpty()) artists << clean;
      }
      const double durSec = item.value("duration").toDouble() / 1000.0;
      const int exp = item.contains("isExplicit") ? (item.value("isExplicit").toBool() ? 1 : 0) : -1;
      ++pos;
      tracks << makeSpotifyRow(pos, tid, tTitle, artists, albumName, durSec, cover, exp,
                               kind == "album" ? pos : 0, 1, albumYear);
    }
  }

  return {{"title", name}, {"owner", owner}, {"cover", cover}, {"tracks", tracks}, {"totalCount", int(tracks.size())}};
}

SpotifyImporter::SpotifyImporter(Online *online) : QObject(online), ownerOnline(online) {
  netIdleTimer.setSingleShot(true);
  netIdleTimer.setInterval(5000);
  connect(&netIdleTimer, &QTimer::timeout, this, [this] {
    if (!activeReply && net) {
      net->deleteLater();
      net = nullptr;
    }
  });
  pageDelayTimer.setSingleShot(true);
  pageDelayTimer.setInterval(150);
  connect(&pageDelayTimer, &QTimer::timeout, this, [this] {
    if (m_loading) fetchPlaylistPage(requestGen);
  });
}

SpotifyImporter::~SpotifyImporter() { shutdown(); }

QNetworkAccessManager *SpotifyImporter::ensureNet() {
  netIdleTimer.stop();
  if (!net) {
    net = new QNetworkAccessManager(this);
    net->setCookieJar(new QNetworkCookieJar(net));
  }
  return net;
}

void SpotifyImporter::scheduleNetCleanup() {
  if (!activeReply && net) netIdleTimer.start();
}

void SpotifyImporter::abortActive() {
  pageDelayTimer.stop();
  // detach and disconnect before abort so a synchronous finished signal cannot clear activeReply first
  if (auto *reply = std::exchange(activeReply, nullptr)) {
    reply->disconnect(this);
    reply->abort();
    reply->deleteLater();
  }
  scheduleNetCleanup();
}

QVariantList SpotifyImporter::entries() const {
  QVariantList out;
  out.reserve(rows.size());
  for (const auto &v : rows) {
    auto item = v.toMap();
    item["selected"] = selected.contains(item.value("key").toString());
    out << item;
  }
  return out;
}

bool SpotifyImporter::allSelected() const {
  int selectableCount = 0;
  for (const auto &v : rows)
    if (v.toMap().value("selectable").toBool()) ++selectableCount;
  return selectableCount > 0 && selectableCount == selected.size();
}

void SpotifyImporter::show(const QString &input) {
  if (!input.trimmed().isEmpty()) load(input);
  emit opened();
}

void SpotifyImporter::load(const QString &input) {
  cancel();
  rows.clear();
  selected.clear();
  m_title.clear();
  m_owner.clear();
  m_cover.clear();
  m_totalCount = 0;
  nextOffset = 0;

  const auto parsed = parseUrl(input);
  if (parsed.isEmpty()) {
    source = input.trimmed();
    m_kind.clear();
    m_id.clear();
    m_status = "Paste a public Spotify playlist, album, or track link";
    emit changed();
    return;
  }

  const quint64 gen = ++requestGen;
  m_loading = true;
  autoSelectMissing = true;
  source = parsed.value("url").toString();
  m_kind = parsed.value("kind").toString();
  m_id = parsed.value("id").toString();
  m_status = "Loading Spotify metadata…";
  emit changed();

  if (m_kind == "short") {
    resolveShortLink(source, gen);
  } else if (m_kind == "playlist") {
    startPlaylistPathfinder(m_id, gen);
  } else {
    fetchEmbed(m_kind, m_id, gen);
  }
}

void SpotifyImporter::resolveShortLink(const QString &shortUrl, quint64 gen) {
  QNetworkRequest req{QUrl(shortUrl)};
  req.setRawHeader("User-Agent", kBrowserUa);
  req.setAttribute(QNetworkRequest::RedirectPolicyAttribute, QNetworkRequest::NoLessSafeRedirectPolicy);
  req.setTransferTimeout(10000);
  auto *reply = ensureNet()->head(req);
  activeReply = reply;
  connect(reply, &QNetworkReply::finished, this, [this, reply, gen] {
    if (activeReply == reply) activeReply = nullptr;
    const QString resolved = reply->url().toString();
    const bool ok = (reply->error() == QNetworkReply::NoError);
    reply->deleteLater();
    scheduleNetCleanup();
    if (gen != requestGen) return;
    const auto parsed = parseUrl(resolved);
    if (!ok || parsed.isEmpty() || parsed.value("kind").toString() == "short") {
      finishLoading("Could not resolve Spotify short link");
      return;
    }
    source = parsed.value("url").toString();
    m_kind = parsed.value("kind").toString();
    m_id = parsed.value("id").toString();
    if (m_kind == "playlist") startPlaylistPathfinder(m_id, gen);
    else fetchEmbed(m_kind, m_id, gen);
  });
}

void SpotifyImporter::fetchEmbed(const QString &kind, const QString &id, quint64 gen) {
  QNetworkRequest req(QUrl(QString("https://open.spotify.com/embed/%1/%2").arg(kind, id)));
  req.setRawHeader("User-Agent", kBrowserUa);
  req.setTransferTimeout(15000);
  auto *reply = ensureNet()->get(req);
  activeReply = reply;
  connect(reply, &QNetworkReply::readyRead, reply, [reply] {
    if (reply->bytesAvailable() > kMaxSpotifyResponseBytes) reply->abort();
  });
  connect(reply, &QNetworkReply::finished, this, [this, reply, kind, id, gen] {
    if (activeReply == reply) activeReply = nullptr;
    const bool ok = (reply->error() == QNetworkReply::NoError);
    const QByteArray html = ok ? reply->readAll() : QByteArray();
    const QString err = reply->errorString();
    reply->deleteLater();
    scheduleNetCleanup();
    if (gen != requestGen) return;
    if (!ok || html.isEmpty()) {
      finishLoading("Could not load Spotify page: " + err);
      return;
    }
    const auto parsed = parseEmbedHtml(html, kind, id);
    if (parsed.contains("error")) {
      finishLoading(parsed.value("error").toString());
      return;
    }
    m_title = parsed.value("title").toString();
    m_owner = parsed.value("owner").toString();
    m_cover = parsed.value("cover").toString();
    m_totalCount = parsed.value("totalCount").toInt();
    appendTracks(parsed.value("tracks").toList(), true);
    finishLoading();
  });
}

void SpotifyImporter::startPlaylistPathfinder(const QString &id, quint64 gen) {
  const qint64 now = QDateTime::currentMSecsSinceEpoch();
  if (!cachedToken.isEmpty() && tokenExpiresMs - 60000 > now) {
    fetchPlaylistMetadata(gen);
    return;
  }

  QNetworkRequest req(QUrl("https://open.spotify.com/playlist/" + id));
  req.setRawHeader("User-Agent", kBrowserUa);
  req.setTransferTimeout(15000);
  auto *reply = ensureNet()->get(req);
  activeReply = reply;
  connect(reply, &QNetworkReply::readyRead, reply, [reply] {
    if (reply->bytesAvailable() > kMaxSpotifyResponseBytes) reply->abort();
  });
  connect(reply, &QNetworkReply::finished, this, [this, reply, id, gen] {
    if (activeReply == reply) activeReply = nullptr;
    const bool ok = (reply->error() == QNetworkReply::NoError);
    const QByteArray htmlBytes = ok ? reply->readAll() : QByteArray();
    reply->deleteLater();
    scheduleNetCleanup();
    if (gen != requestGen) return;
    if (!ok || htmlBytes.isEmpty()) {
      fetchEmbed("playlist", id, gen);
      return;
    }
    const QString html = QString::fromUtf8(htmlBytes);
    qint64 serverTimeSec = QDateTime::currentSecsSinceEpoch();
    static const QRegularExpression cfgRx(
        R"(<script\s+id="appServerConfig"[^>]*>(.*?)</script>)", QRegularExpression::DotMatchesEverythingOption);
    if (const auto cm = cfgRx.match(html); cm.hasMatch()) {
      const QByteArray decoded = QByteArray::fromBase64(cm.captured(1).trimmed().toUtf8());
      const QJsonObject cfg = QJsonDocument::fromJson(decoded).object();
      if (cfg.contains("serverTime")) serverTimeSec = cfg.value("serverTime").toInteger(serverTimeSec);
      const QString cv = cfg.value("clientVersion").toString();
      if (!cv.isEmpty()) clientVersion = cv;
    }

    static const QRegularExpression bundleRx(
        R"(https://open\.spotifycdn\.com/cdn/build/web-player/web-player\.[a-f0-9]+\.js)");
    if (const auto bm = bundleRx.match(html); bm.hasMatch()) {
      fetchWebPlayerBundle(bm.captured(0), serverTimeSec, gen);
    } else {
      const auto fb = fallbackTotpSecrets().first();
      requestWebToken(fb.secret, fb.version, serverTimeSec, gen);
    }
  });
}

void SpotifyImporter::fetchWebPlayerBundle(const QString &bundleUrl, qint64 serverTimeSec, quint64 gen) {
  QNetworkRequest req{QUrl(bundleUrl)};
  req.setRawHeader("User-Agent", kBrowserUa);
  req.setTransferTimeout(15000);
  auto *reply = ensureNet()->get(req);
  activeReply = reply;
  connect(reply, &QNetworkReply::readyRead, reply, [reply] {
    if (reply->bytesAvailable() > kMaxSpotifyResponseBytes) reply->abort();
  });
  connect(reply, &QNetworkReply::finished, this, [this, reply, serverTimeSec, gen] {
    if (activeReply == reply) activeReply = nullptr;
    const QByteArray jsBytes = (reply->error() == QNetworkReply::NoError) ? reply->readAll() : QByteArray();
    reply->deleteLater();
    scheduleNetCleanup();
    if (gen != requestGen) return;

    const QString js = QString::fromUtf8(jsBytes);
    // fix bundle scraping regexes so rotated persisted query hashes and totp secrets are picked up dynamically
    static const QRegularExpression contentsRx(R"rx("fetchPlaylistContents"\s*,\s*"query"\s*,\s*"([a-f0-9]{64})")rx");
    if (const auto m = contentsRx.match(js); m.hasMatch()) contentsHash = m.captured(1);
    static const QRegularExpression metaRx(R"rx("fetchPlaylistMetadata"\s*,\s*"query"\s*,\s*"([a-f0-9]{64})")rx");
    if (const auto m = metaRx.match(js); m.hasMatch()) metadataHash = m.captured(1);

    int bestVer = -1;
    QString bestSecret;
    static const QRegularExpression secretRx(R"(\{secret:\s*(['"])((?:\\.|(?!\1).)+)\1\s*,\s*version:\s*(\d+)\})");
    auto it = secretRx.globalMatch(js);
    while (it.hasNext()) {
      const auto m = it.next();
      const int v = m.captured(3).toInt();
      if (v > bestVer) {
        bestVer = v;
        bestSecret = m.captured(2);
      }
    }
    if (bestVer < 0 || bestSecret.isEmpty()) {
      const auto fb = fallbackTotpSecrets().first();
      bestVer = fb.version;
      bestSecret = fb.secret;
    } else {
      bestSecret = unescapeJsString(bestSecret);
    }
    requestWebToken(bestSecret, bestVer, serverTimeSec, gen);
  });
}

void SpotifyImporter::requestWebToken(const QString &secret, int version, qint64 serverTimeSec, quint64 gen) {
  const qint64 nowMs = QDateTime::currentMSecsSinceEpoch();
  const QString totp = generateSpotifyTotp(secret, nowMs);
  const QString totpServer = generateSpotifyTotp(secret, serverTimeSec * 1000LL);

  QUrl url("https://open.spotify.com/api/token");
  QUrlQuery q;
  q.addQueryItem("reason", "init");
  q.addQueryItem("productType", "web_player");
  q.addQueryItem("totp", totp);
  q.addQueryItem("totpServer", totpServer);
  q.addQueryItem("totpVer", QString::number(version));
  url.setQuery(q);

  QNetworkRequest req(url);
  req.setRawHeader("User-Agent", kBrowserUa);
  req.setRawHeader("Referer", ("https://open.spotify.com/playlist/" + m_id).toUtf8());
  req.setRawHeader("spotify-app-version", clientVersion.toUtf8());
  req.setRawHeader("app-platform", "WebPlayer");
  req.setTransferTimeout(10000);

  auto *reply = ensureNet()->get(req);
  activeReply = reply;
  connect(reply, &QNetworkReply::finished, this, [this, reply, gen] {
    if (activeReply == reply) activeReply = nullptr;
    const bool ok = (reply->error() == QNetworkReply::NoError);
    const QByteArray body = ok ? reply->readAll() : QByteArray();
    reply->deleteLater();
    scheduleNetCleanup();
    if (gen != requestGen) return;

    const QJsonObject obj = QJsonDocument::fromJson(body).object();
    const QString token = obj.value("accessToken").toString();
    if (!ok || token.isEmpty()) {
      // fall back cleanly to embed json if spotify rotates totp rules
      fetchEmbed("playlist", m_id, gen);
      return;
    }
    cachedToken = token;
    tokenExpiresMs = obj.value("accessTokenExpirationTimestampMs").toInteger(QDateTime::currentMSecsSinceEpoch() + 1800000LL);
    fetchPlaylistMetadata(gen);
  });
}

void SpotifyImporter::fetchPlaylistMetadata(quint64 gen) {
  if (metadataHash.isEmpty()) {
    fetchPlaylistPage(gen);
    return;
  }
  const QJsonObject vars{{"uri", "spotify:playlist:" + m_id}, {"offset", 0}, {"limit", 1}};
  const QJsonObject ext{{"persistedQuery", QJsonObject{{"version", 1}, {"sha256Hash", metadataHash}}}};
  QUrl url("https://api-partner.spotify.com/pathfinder/v1/query");
  QUrlQuery q;
  q.addQueryItem("operationName", "fetchPlaylistMetadata");
  q.addQueryItem("variables", QString::fromUtf8(QJsonDocument(vars).toJson(QJsonDocument::Compact)));
  q.addQueryItem("extensions", QString::fromUtf8(QJsonDocument(ext).toJson(QJsonDocument::Compact)));
  url.setQuery(q);

  QNetworkRequest req(url);
  req.setRawHeader("User-Agent", kBrowserUa);
  req.setRawHeader("Authorization", ("Bearer " + cachedToken).toUtf8());
  req.setRawHeader("app-platform", "WebPlayer");
  req.setTransferTimeout(10000);

  auto *reply = ensureNet()->get(req);
  activeReply = reply;
  connect(reply, &QNetworkReply::finished, this, [this, reply, gen] {
    if (activeReply == reply) activeReply = nullptr;
    const QByteArray body = (reply->error() == QNetworkReply::NoError) ? reply->readAll() : QByteArray();
    reply->deleteLater();
    scheduleNetCleanup();
    if (gen != requestGen) return;

    const QJsonObject pv2 = QJsonDocument::fromJson(body).object()
                                .value("data").toObject()
                                .value("playlistV2").toObject();
    if (!pv2.isEmpty()) {
      m_title = pv2.value("name").toString();
      m_owner = pv2.value("ownerV2").toObject().value("data").toObject().value("name").toString();
      m_totalCount = pv2.value("content").toObject().value("totalCount").toInt();
      const auto imgItems = pv2.value("images").toObject().value("items").toArray();
      if (!imgItems.isEmpty())
        m_cover = largestImageUrl(imgItems.first().toObject().value("sources").toArray());
      emit changed();
    }
    fetchPlaylistPage(gen);
  });
}

void SpotifyImporter::fetchPlaylistPage(quint64 gen) {
  const int pageSize = 50;
  const QJsonObject vars{{"uri", "spotify:playlist:" + m_id}, {"offset", nextOffset}, {"limit", pageSize}};
  const QJsonObject ext{{"persistedQuery", QJsonObject{{"version", 1}, {"sha256Hash", contentsHash}}}};
  QUrl url("https://api-partner.spotify.com/pathfinder/v1/query");
  QUrlQuery q;
  q.addQueryItem("operationName", "fetchPlaylistContents");
  q.addQueryItem("variables", QString::fromUtf8(QJsonDocument(vars).toJson(QJsonDocument::Compact)));
  q.addQueryItem("extensions", QString::fromUtf8(QJsonDocument(ext).toJson(QJsonDocument::Compact)));
  url.setQuery(q);

  QNetworkRequest req(url);
  req.setRawHeader("User-Agent", kBrowserUa);
  req.setRawHeader("Authorization", ("Bearer " + cachedToken).toUtf8());
  req.setRawHeader("app-platform", "WebPlayer");
  req.setTransferTimeout(15000);

  auto *reply = ensureNet()->get(req);
  activeReply = reply;
  connect(reply, &QNetworkReply::readyRead, reply, [reply] {
    if (reply->bytesAvailable() > kMaxSpotifyResponseBytes) reply->abort();
  });
  connect(reply, &QNetworkReply::finished, this, [this, reply, gen, pageSize] {
    if (activeReply == reply) activeReply = nullptr;
    const int httpCode = reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt();
    const bool ok = (reply->error() == QNetworkReply::NoError && httpCode >= 200 && httpCode < 300);
    const QByteArray body = ok ? reply->readAll() : QByteArray();
    reply->deleteLater();
    scheduleNetCleanup();
    if (gen != requestGen) return;

    if (!ok || body.isEmpty()) {
      if (httpCode == 401) {
        cachedToken.clear();
        tokenExpiresMs = 0;
      }
      if (rows.isEmpty()) {
        fetchEmbed("playlist", m_id, gen);
        return;
      }
      const QString msg = httpCode == 429
          ? QStringLiteral("Spotify rate limited further pages; loaded partial playlist")
          : QStringLiteral("Could not load remaining Spotify pages; loaded partial playlist");
      finishLoading(msg);
      return;
    }

    const QJsonObject content = QJsonDocument::fromJson(body).object()
                                    .value("data").toObject()
                                    .value("playlistV2").toObject()
                                    .value("content").toObject();
    const QJsonArray items = content.value("items").toArray();
    if (content.contains("totalCount")) m_totalCount = content.value("totalCount").toInt(m_totalCount);

    if (items.isEmpty() && rows.isEmpty()) {
      fetchEmbed("playlist", m_id, gen);
      return;
    }

    QVariantList pageTracks;
    for (const auto &v : items) {
      const QJsonObject itemV2 = v.toObject().value("itemV2").toObject().value("data").toObject();
      if (itemV2.isEmpty()) continue;
      const QString uri = itemV2.value("uri").toString();
      if (!uri.startsWith("spotify:track:")) continue;
      const QString tid = uri.section(':', 2, 2);
      const QString tName = itemV2.value("name").toString();
      QStringList artists;
      for (const auto &av : itemV2.value("artists").toObject().value("items").toArray()) {
        const QString a = av.toObject().value("profile").toObject().value("name").toString().trimmed();
        if (!a.isEmpty()) artists << a;
      }
      const QJsonObject albumObj = itemV2.value("albumOfTrack").toObject();
      const QString albumName = albumObj.value("name").toString();
      QString trackCover = largestImageUrl(albumObj.value("coverArt").toObject().value("sources").toArray());
      if (trackCover.isEmpty()) trackCover = m_cover;
      const double durMs = itemV2.value("trackDuration").toObject().value("totalMilliseconds").toDouble(
          itemV2.value("duration").toObject().value("totalMilliseconds").toDouble());
      const QString rating = itemV2.value("contentRating").toObject().value("label").toString();
      const int exp = rating.isEmpty() ? -1 : (rating.compare("EXPLICIT", Qt::CaseInsensitive) == 0 ? 1 : 0);
      const int trackNum = itemV2.value("trackNumber").toInt();
      const int discNum = itemV2.value("discNumber").toInt(1);
      pageTracks << makeSpotifyRow(rows.size() + pageTracks.size() + 1, tid, tName, artists, albumName,
                                   durMs / 1000.0, trackCover, exp, trackNum, discNum, 0);
    }

    appendTracks(pageTracks, false);
    nextOffset += int(items.size());
    if (int(items.size()) >= pageSize && (m_totalCount == 0 || nextOffset < m_totalCount)) {
      m_status = QString("Loaded %1 of %2 tracks…").arg(rows.size()).arg(std::max(m_totalCount, int(rows.size())));
      emit changed();
      pageDelayTimer.start();
    } else {
      finishLoading();
    }
  });
}

void SpotifyImporter::appendTracks(const QVariantList &tracks, bool reset) {
  if (reset) {
    rows.clear();
    selected.clear();
  }
  for (const auto &v : tracks) {
    auto item = v.toMap();
    const QString tid = item.value("id").toString();
    const bool alreadyLocal = ownerOnline && !tid.isEmpty() && ownerOnline->hasSpotifyTrackInLibrary(tid);
    item["inLibrary"] = alreadyLocal;
    rows << item;
    if (autoSelectMissing && item.value("selectable").toBool() && !alreadyLocal)
      selected.insert(item.value("key").toString());
  }
  emit changed();
}

void SpotifyImporter::finishLoading(const QString &statusMsg) {
  m_loading = false;
  if (autoSelectMissing) {
    if (selected.isEmpty()) {
      for (const auto &v : rows) {
        const auto item = v.toMap();
        if (item.value("selectable").toBool()) selected.insert(item.value("key").toString());
      }
    }
    autoSelectMissing = false;
  }
  if (!statusMsg.isEmpty()) m_status = statusMsg;
  else if (rows.isEmpty()) m_status = "No accessible tracks found (check that the playlist is public)";
  else m_status.clear();
  emit changed();
}

void SpotifyImporter::toggle(const QString &key) {
  autoSelectMissing = false;
  for (const auto &v : rows) {
    const auto item = v.toMap();
    if (item.value("key").toString() == key && item.value("selectable").toBool()) {
      if (selected.contains(key)) selected.remove(key);
      else selected.insert(key);
      emit changed();
      return;
    }
  }
}

void SpotifyImporter::toggleAll() {
  autoSelectMissing = false;
  if (allSelected()) selected.clear();
  else {
    for (const auto &v : rows) {
      const auto item = v.toMap();
      if (item.value("selectable").toBool()) selected.insert(item.value("key").toString());
    }
  }
  emit changed();
}

void SpotifyImporter::selectNotInLibrary() {
  autoSelectMissing = false;
  selected.clear();
  for (const auto &v : rows) {
    const auto item = v.toMap();
    if (item.value("selectable").toBool() && !item.value("inLibrary").toBool())
      selected.insert(item.value("key").toString());
  }
  emit changed();
}

void SpotifyImporter::overrideEntryUrl(const QString &key, const QString &audioUrl) {
  const QString trimmed = audioUrl.trimmed();
  for (int i = 0; i < rows.size(); ++i) {
    auto item = rows[i].toMap();
    if (item.value("key").toString() == key) {
      item["overrideUrl"] = trimmed;
      rows[i] = item;
      emit changed();
      return;
    }
  }
}

QVariantMap SpotifyImporter::download(const QString &audioKind, const QString &destination,
                                      bool again, const QString &playlistName) {
  if (m_loading) return {{"error", "Wait for the Spotify playlist to finish loading"}};
  QVariantList chosen;
  for (const auto &v : rows)
    if (selected.contains(v.toMap().value("key").toString())) chosen << v;
  if (chosen.isEmpty()) return {{"error", "Select at least one song"}};
  auto result = ownerOnline->enqueueBatch(chosen, audioKind, destination, again, playlistName);
  if (result.contains("error")) {
    m_status = result.value("error").toString();
  } else {
    selected.clear();
    m_status = QString("%1 downloads queued · %2 duplicates skipped")
                   .arg(result.value("queued").toInt())
                   .arg(result.value("skipped").toInt());
    if (!result.value("playlistId").toString().isEmpty())
      m_status = "Created playlist: " + result.value("playlistName").toString() + " · " + m_status;
  }
  emit changed();
  return result;
}

void SpotifyImporter::dismiss() {
  cancel();
  autoSelectMissing = false;
  rows.clear();
  selected.clear();
  m_status = source.isEmpty() ? QString() : QStringLiteral("Load the link to choose songs");
  emit changed();
}

void SpotifyImporter::cancel() {
  ++requestGen;
  autoSelectMissing = false;
  abortActive();
  if (m_loading) {
    m_loading = false;
    m_status = "Loading canceled";
  }
  emit changed();
}

void SpotifyImporter::shutdown() {
  ++requestGen;
  abortActive();
  if (net) {
    delete net;
    net = nullptr;
  }
}
