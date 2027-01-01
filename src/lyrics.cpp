#include "lyrics.h"
#include "platformfiles.h"
#include "tagcleanup.h"
#include <QDateTime>
#include <QDir>
#include <QFile>
#include <QFileInfo>
#include <QJsonArray>
#include <QJsonDocument>
#include <QJsonObject>
#include <QNetworkRequest>
#include <QRegularExpression>
#include <QSaveFile>
#include <QScopeGuard>
#include <QUrlQuery>
#include <QUuid>
#include <algorithm>
#include <cmath>
#include <utility>
#include <taglib/fileref.h>
#include <taglib/id3v2tag.h>
#include <taglib/mpegfile.h>
#include <taglib/synchronizedlyricsframe.h>
#include <taglib/tpropertymap.h>
#include <taglib/unsynchronizedlyricsframe.h>

namespace {
constexpr qint64 kMaxLyricsResponseBytes = 2 * 1024 * 1024;
constexpr qint64 kNegativeCacheTtlMs = 7LL * 24 * 60 * 60 * 1000;
constexpr int kMinOffsetMs = -30000;
constexpr int kMaxOffsetMs = 30000;

QByteArray lrclibUserAgent() {
  return QByteArray("SillyPlayer/") + QByteArray(SILLYPLAYER_VERSION) +
         QByteArray(" (https://github.com/Luis-Tanese/SillyPlayer)");
}

bool isCreditLine(const QString &line) {
  const QString t = line.trimmed();
  if (t.isEmpty()) return false;
  static const QRegularExpression rx(
      R"(^(?:synced|lyrics|composed|written|produced|arranged|translated|timed)\s+by\b|^作词\s*[:：]|^作曲\s*[:：]|^编曲\s*[:：])",
      QRegularExpression::CaseInsensitiveOption);
  return rx.match(t).hasMatch();
}

int parseTimestampMs(const QString &minStr, const QString &secStr, const QString &fracStr) {
  const int mins = minStr.toInt();
  const int secs = secStr.toInt();
  int ms = 0;
  if (!fracStr.isEmpty()) {
    if (fracStr.size() == 1) ms = fracStr.toInt() * 100;
    else if (fracStr.size() == 2) ms = fracStr.toInt() * 10;
    else ms = fracStr.left(3).toInt();
  }
  return mins * 60000 + secs * 1000 + ms;
}

QString formatLrcTimestamp(int ms) {
  ms = std::max(0, ms);
  const int mins = ms / 60000;
  const int secs = (ms % 60000) / 1000;
  const int cs = (ms % 1000) / 10;
  return QString("[%1:%2.%3]")
      .arg(mins, 2, 10, QLatin1Char('0'))
      .arg(secs, 2, 10, QLatin1Char('0'))
      .arg(cs, 2, 10, QLatin1Char('0'));
}

QString stripInlineWordStamps(const QString &text) {
  static const QRegularExpression wordStamp(R"(<\d{1,3}:\d{2}(?:[.:]\d{1,3})?>)");
  QString out = text;
  out.replace(wordStamp, "");
  return out.trimmed();
}

QString cleanLookupArtist(const QString &artist) {
  QString s = artist.trimmed();
  if (s.compare("Unknown artist", Qt::CaseInsensitive) == 0) return {};
  static const QRegularExpression topicSuffix(R"(\s*-\s*Topic$)", QRegularExpression::CaseInsensitiveOption);
  s.replace(topicSuffix, "");
  return s.trimmed();
}

QString readTextFile(const QString &path) {
  QFile f(path);
  if (!f.exists() || f.size() <= 0 || f.size() > kMaxLyricsResponseBytes) return {};
  if (!f.open(QIODevice::ReadOnly)) return {};
  return QString::fromUtf8(f.readAll());
}

QString normalizeCandidateTitle(const QString &s) {
  QString out = cleanSongTitle(s).toLower();
  static const QRegularExpression nonAlnum(R"([^\p{L}\p{N}]+)");
  out.replace(nonAlnum, " ");
  return out.trimmed();
}

bool titlesRoughlyMatch(const QString &a, const QString &b) {
  const QString na = normalizeCandidateTitle(a);
  const QString nb = normalizeCandidateTitle(b);
  if (na.isEmpty() || nb.isEmpty()) return false;
  if (na == nb || na.contains(nb) || nb.contains(na)) return true;
  const QStringList wa = na.split(' ', Qt::SkipEmptyParts);
  const QStringList wb = nb.split(' ', Qt::SkipEmptyParts);
  int common = 0;
  for (const auto &w : wa) if (wb.contains(w)) ++common;
  return common > 0 && double(common * 2) / double(wa.size() + wb.size()) >= 0.5;
}
} // namespace

bool LyricsManager::looksSynced(const QString &text) {
  if (text.trimmed().isEmpty()) return false;
  static const QRegularExpression tsRx(R"(^\s*\[\d{1,3}:\d{2}(?:[.:]\d{1,3})?\])");
  int matchedLines = 0;
  const auto split = text.split('\n');
  for (const auto &raw : split) {
    if (tsRx.match(raw).hasMatch()) {
      if (++matchedLines >= 2) return true;
    }
  }
  return matchedLines == 1 && split.size() <= 3;
}

ParsedLyrics LyricsManager::parse(const QString &text, double trackDurationSec) {
  ParsedLyrics out;
  const QString normalized = QString(text).replace("\r\n", "\n").replace('\r', '\n').trimmed();
  if (normalized.isEmpty()) return out;

  const bool isLrc = looksSynced(normalized);
  static const QRegularExpression offsetRx(R"(^\s*\[offset:\s*([+-]?\d+)\s*\]\s*$)",
                                           QRegularExpression::CaseInsensitiveOption);
  static const QRegularExpression lengthRx(R"(^\s*\[length:\s*(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?\s*\]\s*$)",
                                           QRegularExpression::CaseInsensitiveOption);
  static const QRegularExpression metaRx(R"(^\s*\[[a-z]{2,12}:[^\]]*\]\s*$)",
                                         QRegularExpression::CaseInsensitiveOption);
  static const QRegularExpression stampRx(R"(\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?\])");

  QStringList plainParts;
  if (isLrc) {
    out.synced = true;
    for (const auto &rawLine : normalized.split('\n')) {
      const QString trimmed = rawLine.trimmed();
      if (trimmed.isEmpty()) continue;
      if (const auto om = offsetRx.match(trimmed); om.hasMatch()) {
        out.tagOffsetMs = std::clamp(om.captured(1).toInt(), kMinOffsetMs, kMaxOffsetMs);
        continue;
      }
      if (const auto lm = lengthRx.match(trimmed); lm.hasMatch()) {
        out.lengthMs = parseTimestampMs(lm.captured(1), lm.captured(2), lm.captured(3));
        continue;
      }
      QVector<int> times;
      int lastEnd = 0;
      auto it = stampRx.globalMatch(trimmed);
      while (it.hasNext()) {
        const auto m = it.next();
        if (m.capturedStart() > lastEnd && !trimmed.mid(lastEnd, m.capturedStart() - lastEnd).trimmed().isEmpty())
          break;
        times.append(parseTimestampMs(m.captured(1), m.captured(2), m.captured(3)));
        lastEnd = m.capturedEnd();
      }
      if (times.isEmpty()) {
        if (metaRx.match(trimmed).hasMatch()) continue;
        continue;
      }
      const QString body = stripInlineWordStamps(trimmed.mid(lastEnd));
      if (isCreditLine(body)) continue;
      for (const int t : times) out.lines.append({t, body});
      if (!body.isEmpty()) plainParts << body;
    }
    std::stable_sort(out.lines.begin(), out.lines.end(),
                     [](const LyricLine &a, const LyricLine &b) { return a.timeMs < b.timeMs; });
    // scale timestamps when lrc [length:] differs by >3% so sped-up or nightcore tracks stay aligned
    if (out.lengthMs > 10000 && trackDurationSec > 10.0) {
      const double durMs = trackDurationSec * 1000.0;
      const double ratio = durMs / double(out.lengthMs);
      if (std::abs(ratio - 1.0) > 0.03 && ratio >= 0.4 && ratio <= 2.5) {
        for (auto &line : out.lines) line.timeMs = int(std::llround(double(line.timeMs) * ratio));
      }
    }
  } else {
    out.synced = false;
    for (const auto &rawLine : normalized.split('\n')) {
      const QString body = rawLine.trimmed();
      if (isCreditLine(body)) continue;
      out.lines.append({0, body});
      if (!body.isEmpty()) plainParts << body;
    }
  }
  out.plainText = plainParts.join('\n');
  return out;
}

double LyricsManager::timelineMisfit(const ParsedLyrics &parsed, double trackDurationSec) {
  if (!parsed.synced || parsed.lines.isEmpty() || trackDurationSec <= 1.0) return 1.0;
  const double lastSec = double(parsed.lines.last().timeMs) / 1000.0;
  return std::abs(lastSec - trackDurationSec) / trackDurationSec;
}

bool LyricsManager::isPlausible(const ParsedLyrics &parsed, double trackDurationSec) {
  if (parsed.lines.isEmpty()) return false;
  if (!parsed.synced || trackDurationSec < 30.0) return true;
  const double lastSec = double(parsed.lines.last().timeMs) / 1000.0;
  return lastSec >= trackDurationSec * 0.40 && lastSec <= trackDurationSec + 15.0;
}

QString LyricsManager::readEmbeddedLyrics(const QString &audioPath) {
  if (audioPath.isEmpty() || !QFileInfo::exists(audioPath)) return {};
  auto f = taggedFile(audioPath);
  if (f.isNull() || !f.file()) return {};
  if (auto *mp3 = dynamic_cast<TagLib::MPEG::File *>(f.file())) {
    if (auto *tag = mp3->ID3v2Tag()) {
      const auto syltFrames = tag->frameListMap()["SYLT"];
      if (!syltFrames.isEmpty()) {
        if (auto *sylt = dynamic_cast<TagLib::ID3v2::SynchronizedLyricsFrame *>(syltFrames.front())) {
          if (sylt->timestampFormat() == TagLib::ID3v2::SynchronizedLyricsFrame::AbsoluteMilliseconds) {
            QStringList lines;
            for (const auto &entry : sylt->synchedText()) {
              const QString text = QString::fromStdString(entry.text.to8Bit(true)).trimmed();
              lines << (formatLrcTimestamp(int(entry.time)) + text);
            }
            const QString joined = lines.join('\n').trimmed();
            if (!joined.isEmpty()) return joined;
          }
        }
      }
      const auto usltFrames = tag->frameListMap()["USLT"];
      if (!usltFrames.isEmpty()) {
        if (auto *uslt = dynamic_cast<TagLib::ID3v2::UnsynchronizedLyricsFrame *>(usltFrames.front())) {
          const QString text = QString::fromStdString(uslt->text().to8Bit(true)).trimmed();
          if (!text.isEmpty()) return text;
        }
      }
    }
  }
  const auto props = f.file()->properties();
  for (const char *key : {"LYRICS", "UNSYNCEDLYRICS"}) {
    if (props.contains(key) && !props[key].isEmpty()) {
      const QString val = QString::fromStdString(props[key].front().to8Bit(true)).trimmed();
      if (!val.isEmpty()) return val;
    }
  }
  return {};
}

QString LyricsManager::writeEmbeddedLyrics(const QString &audioPath, const QString &lyricsText) {
  const QFileInfo original(audioPath);
  if (!original.isFile()) return "Audio file not found";
  QFile testOpen(audioPath);
  if (!testOpen.open(QIODevice::ReadWrite)) return "Cannot write metadata: " + testOpen.errorString();
  testOpen.close();

  const QString temporary = original.absolutePath() + "/.sillyplayer-lyrics-" +
                            QUuid::createUuid().toString(QUuid::WithoutBraces) + "." + original.suffix();
  if (!QFile::copy(audioPath, temporary)) return "Cannot stage temporary file for lyrics tag";
  auto cleanup = qScopeGuard([temporary] { QFile::remove(temporary); });

  // guard against TagLib::MPEG::File prepending an ID3v2 header onto a non-MP3 container renamed to .mp3
  if (original.suffix().compare("mp3", Qt::CaseInsensitive) == 0) {
    QFile probe(temporary);
    if (probe.open(QIODevice::ReadOnly)) {
      QByteArray hdr = probe.read(16);
      if (hdr.size() >= 10 && hdr.startsWith("ID3")) {
        const qint64 id3Size = 10 + ((qint64(uchar(hdr[6]) & 0x7F) << 21) |
                                     (qint64(uchar(hdr[7]) & 0x7F) << 14) |
                                     (qint64(uchar(hdr[8]) & 0x7F) << 7) |
                                     qint64(uchar(hdr[9]) & 0x7F));
        if (probe.seek(id3Size)) hdr = probe.read(16);
      }
      const bool nonMp3Container =
          hdr.startsWith("fLaC") || hdr.startsWith("OggS") ||
          hdr.startsWith("\x1A\x45\xDF\xA3") ||
          (hdr.size() >= 12 && hdr.startsWith("RIFF") && hdr.mid(8, 4) == "WAVE") ||
          (hdr.size() >= 8 && hdr.mid(4, 4) == "ftyp");
      if (nonMp3Container)
        return "This file is not an MP3 container despite its .mp3 extension; rename it before editing tags";
    }
  }

  auto f = taggedFile(temporary);
  if (f.isNull() || !f.file()) return "Unsupported audio format for embedded lyrics";

  const ParsedLyrics parsed = parse(lyricsText);
  if (auto *mp3 = dynamic_cast<TagLib::MPEG::File *>(f.file())) {
    auto *tag = mp3->ID3v2Tag(true);
    tag->removeFrames("SYLT");
    tag->removeFrames("USLT");
    if (!lyricsText.trimmed().isEmpty()) {
      if (parsed.synced && !parsed.lines.isEmpty()) {
        auto *sylt = new TagLib::ID3v2::SynchronizedLyricsFrame(TagLib::String::UTF8);
        sylt->setLanguage("eng");
        sylt->setTimestampFormat(TagLib::ID3v2::SynchronizedLyricsFrame::AbsoluteMilliseconds);
        sylt->setType(TagLib::ID3v2::SynchronizedLyricsFrame::Lyrics);
        TagLib::ID3v2::SynchronizedLyricsFrame::SynchedTextList list;
        for (const auto &line : parsed.lines)
          list.append(TagLib::ID3v2::SynchronizedLyricsFrame::SynchedText(
              std::max(0, line.timeMs), TagLib::String(line.text.toStdString(), TagLib::String::UTF8)));
        sylt->setSynchedText(list);
        tag->addFrame(sylt);
      }
      auto *uslt = new TagLib::ID3v2::UnsynchronizedLyricsFrame(TagLib::String::UTF8);
      uslt->setLanguage("eng");
      const QString plain = parsed.synced ? parsed.plainText : lyricsText.trimmed();
      uslt->setText(TagLib::String(plain.toStdString(), TagLib::String::UTF8));
      tag->addFrame(uslt);
    }
  } else {
    auto props = f.file()->properties();
    if (lyricsText.trimmed().isEmpty()) props.erase("LYRICS");
    else props.replace("LYRICS", TagLib::String(lyricsText.trimmed().toStdString(), TagLib::String::UTF8));
    if (!f.file()->setProperties(props).isEmpty())
      return "This audio format cannot store embedded lyrics";
  }

  if (!f.save()) return "Saving embedded lyrics failed";
  f = TagLib::FileRef();
  const QString err = replaceAudioFile(temporary, audioPath);
  return err.isEmpty() ? QString() : ("Could not replace audio file: " + err);
}

QString LyricsManager::managedSidecarPath(const QString &trackId, const QString &musicDir) {
  if (trackId.isEmpty() || musicDir.trimmed().isEmpty()) return {};
  if (trackId == "." || trackId == ".." || trackId.contains("..") ||
      trackId.contains('/') || trackId.contains('\\')) {
    return {};
  }
  for (const QChar c : trackId) {
    if (c.unicode() < 0x20 || c.unicode() == 0x7F) return {};
  }
  const QString base = QDir::cleanPath(QDir(musicDir).absoluteFilePath(".sillyplayer/lyrics"));
  const QString candidate = QDir::cleanPath(QDir(base).filePath(trackId + ".lrc"));
#ifdef Q_OS_WIN
  const Qt::CaseSensitivity cs = Qt::CaseInsensitive;
#else
  const Qt::CaseSensitivity cs = Qt::CaseSensitive;
#endif
  if (!candidate.startsWith(base + "/", cs)) return {};
  const QString canonBase = QFileInfo(base).canonicalFilePath();
  if (!canonBase.isEmpty()) {
    const QString canonCandidate = QFileInfo(candidate).canonicalFilePath();
    if (!canonCandidate.isEmpty() && !canonCandidate.startsWith(canonBase + "/", cs)) return {};
  }
  return candidate;
}

QString LyricsManager::siblingSidecarPath(const QString &audioPath) {
  if (audioPath.isEmpty()) return {};
  const QFileInfo fi(audioPath);
  return QDir(fi.absolutePath()).filePath(fi.completeBaseName() + ".lrc");
}

LyricsManager::LyricsManager(Store *store, Player *player, QObject *parent)
    : QObject(parent), s(store), p(player) {
  lineTimer.setSingleShot(true);
  connect(&lineTimer, &QTimer::timeout, this, &LyricsManager::rescheduleTimer);

  // tear down short-lived QNetworkAccessManager on idle so CA store and HTTP thread dont linger in RAM
  netIdleTimer.setSingleShot(true);
  netIdleTimer.setInterval(5000);
  connect(&netIdleTimer, &QTimer::timeout, this, [this] {
    if (!activeFetch && !activeSearch && net) {
      net->deleteLater();
      net = nullptr;
    }
  });

  if (p) {
    connect(p, &Player::changed, this, &LyricsManager::rescheduleTimer);
    connect(p, &Player::loadedFile, this, &LyricsManager::rescheduleTimer);
    connect(p, &Player::positionChanged, this, [this] {
      if (m_panelActive && m_synced) rescheduleTimer();
    });
  }
}

LyricsManager::~LyricsManager() { shutdown(); }

void LyricsManager::abortActiveFetch() {
  if (auto *reply = std::exchange(activeFetch, nullptr)) {
    reply->disconnect(this);
    reply->abort();
    reply->deleteLater();
  }
}

void LyricsManager::abortActiveSearch() {
  if (auto *reply = std::exchange(activeSearch, nullptr)) {
    reply->disconnect(this);
    reply->abort();
    reply->deleteLater();
  }
}

void LyricsManager::invalidatePendingFetch() {
  ++fetchGeneration;
  abortActiveFetch();
  inFlightTracks.clear();
  m_loading = false;
  activeFetchForced = false;
  scheduleNetCleanup();
}

void LyricsManager::cancelOnlineWork() {
  const bool hadFetch = m_loading || activeFetch != nullptr || !inFlightTracks.isEmpty();
  const bool hadSearch = m_searching || activeSearch != nullptr;
  ++fetchGeneration;
  ++searchGeneration;
  abortActiveFetch();
  abortActiveSearch();
  inFlightTracks.clear();
  activeFetchForced = false;
  scheduleNetCleanup();
  if (hadFetch) {
    m_loading = false;
    if (m_status.startsWith("Looking up")) m_status.clear();
    emit changed();
  }
  if (hadSearch) {
    m_searching = false;
    emit searchChanged();
  }
}

void LyricsManager::shutdown() {
  if (closing) return;
  closing = true;
  ++fetchGeneration;
  ++searchGeneration;
  lineTimer.stop();
  netIdleTimer.stop();
  abortActiveFetch();
  abortActiveSearch();
  inFlightTracks.clear();
  if (net) {
    delete net;
    net = nullptr;
  }
}

QNetworkAccessManager *LyricsManager::ensureNet() {
  netIdleTimer.stop();
  if (!net) net = new QNetworkAccessManager(this);
  return net;
}

void LyricsManager::scheduleNetCleanup() {
  if (!activeFetch && !activeSearch && net) netIdleTimer.start();
}

QString LyricsManager::musicDir() const {
  return settingsProvider ? settingsProvider().value("musicDir").toString() : QString();
}

bool LyricsManager::autoFetchEnabled() const {
  return settingsProvider ? settingsProvider().value("autoFetchLyrics", true).toBool() : true;
}

bool LyricsManager::saveSidecarEnabled() const {
  return settingsProvider ? settingsProvider().value("saveLyricsSidecar", true).toBool() : true;
}

bool LyricsManager::embedOnSaveEnabled() const {
  return settingsProvider ? settingsProvider().value("embedLyricsInTags", false).toBool() : false;
}

bool LyricsManager::privateMode() const {
  return settingsProvider ? settingsProvider().value("privateMode", false).toBool() : false;
}

void LyricsManager::setPanelActive(bool active) {
  if (m_panelActive == active) return;
  m_panelActive = active;
  emit panelActiveChanged();
  if (m_panelActive) {
    if (!m_trackId.isEmpty() && !hasLyrics() && !m_loading && !m_suppressed && autoFetchEnabled() && !privateMode())
      loadForCurrentTrack(false);
    rescheduleTimer();
  } else {
    lineTimer.stop();
  }
}

void LyricsManager::applyLoaded(const QString &text, const QString &source, int offsetMs, bool picked, bool suppressed) {
  m_rawText = text;
  m_parsed = parse(text, m_trackDuration);
  m_synced = m_parsed.synced;
  m_offsetMs = std::clamp(offsetMs, kMinOffsetMs, kMaxOffsetMs);
  m_source = source;
  m_picked = picked;
  m_suppressed = suppressed;

  m_linesVariant.clear();
  m_linesVariant.reserve(m_parsed.lines.size());
  for (const auto &line : m_parsed.lines) {
    m_linesVariant << QVariantMap{{"timeMs", line.timeMs}, {"text", line.text}};
  }
  m_activeIndex = -1;
  emit changed();
  emit activeIndexChanged();
  rescheduleTimer();
}

void LyricsManager::mirrorSidecar(const QString &trackId, const QString &text) {
  if (!saveSidecarEnabled()) return;
  const QString path = managedSidecarPath(trackId, musicDir());
  if (path.isEmpty()) return;
  if (text.trimmed().isEmpty()) {
    QFile::remove(path);
    return;
  }
  QDir().mkpath(QFileInfo(path).absolutePath());
  QSaveFile f(path);
  if (f.open(QIODevice::WriteOnly | QIODevice::Truncate)) {
    f.write(text.toUtf8());
    f.commit();
  }
}

bool LyricsManager::saveToStore(const QString &trackId, const QString &text, bool synced, const QString &source,
                                int offsetMs, bool picked, bool suppressed, qint64 fetchedAt) {
  if (trackId.isEmpty() || !s) return false;
  // bind non-null empty strings so SQLite NOT NULL columns accept cleared and empty-cache rows
  const QString safeText = text.isNull() ? QStringLiteral("") : text;
  const QString safeSource = source.isNull() ? QStringLiteral("") : source;
  const qint64 now = QDateTime::currentMSecsSinceEpoch();
  const bool ok = s->exec(
      "INSERT INTO track_lyrics(track,lyrics,isSynced,source,offsetMs,picked,suppressed,fetchedAt,updatedAt) "
      "VALUES(?,?,?,?,?,?,?,?,?) "
      "ON CONFLICT(track) DO UPDATE SET lyrics=excluded.lyrics,isSynced=excluded.isSynced,"
      "source=excluded.source,offsetMs=excluded.offsetMs,picked=excluded.picked,"
      "suppressed=excluded.suppressed,fetchedAt=excluded.fetchedAt,updatedAt=excluded.updatedAt",
      {trackId, safeText, synced ? 1 : 0, safeSource, std::clamp(offsetMs, kMinOffsetMs, kMaxOffsetMs),
       picked ? 1 : 0, suppressed ? 1 : 0, fetchedAt, now});
  if (!ok) return false;
  mirrorSidecar(trackId, safeText);
  emit lyricsStored(trackId);
  return true;
}

void LyricsManager::loadForCurrentTrack(bool forceOnline) {
  if (closing) return;
  const QVariantMap track = currentTrackProvider ? currentTrackProvider() : QVariantMap{};
  const QString id = track.value("id").toString();
  const QString path = track.value("path").toString();
  const double duration = track.value("duration").toDouble();

  if (id.isEmpty()) {
    invalidatePendingFetch();
    m_trackId.clear();
    m_audioPath.clear();
    m_trackDuration = 0.0;
    m_status.clear();
    m_error.clear();
    applyLoaded({}, {}, 0, false, false);
    return;
  }

  const bool trackChanged = (id != m_trackId);
  m_trackId = id;
  m_audioPath = path;
  m_trackDuration = duration;
  if (trackChanged) {
    invalidatePendingFetch();
    m_error.clear();
    m_status.clear();
    clearSearch();
  }

  const auto rows = s->rows("SELECT * FROM track_lyrics WHERE track=?", {id});
  const QVariantMap row = rows.isEmpty() ? QVariantMap{} : rows.first().toMap();
  const QString dbLyrics = row.value("lyrics").toString();
  const QString dbSource = row.value("source").toString();
  const int dbOffset = row.value("offsetMs").toInt();
  const bool dbPicked = row.value("picked").toBool();
  const bool dbSuppressed = row.value("suppressed").toBool();
  const qint64 dbFetchedAt = row.value("fetchedAt").toLongLong();

  if (!forceOnline) {
    // keep an explicit user refresh alive when an unrelated library refresh re-emits currentChanged for the same track
    if (!trackChanged && activeFetchForced && (m_loading || activeFetch != nullptr) && !privateMode()) return;

    // priority 1: user-picked or cached lyrics in sqlite
    if (!dbLyrics.trimmed().isEmpty()) {
      invalidatePendingFetch();
      m_status.clear();
      m_error.clear();
      applyLoaded(dbLyrics, dbSource, dbOffset, dbPicked, dbSuppressed);
      return;
    }

    // respect suppression before checking sidecars, embedded tags, or online
    if (dbSuppressed) {
      invalidatePendingFetch();
      m_status.clear();
      m_error.clear();
      applyLoaded({}, {}, dbOffset, dbPicked, true);
      return;
    }

    // priority 2: user sidecar beside audio file or managed .sillyplayer/lyrics/<id>.lrc
    for (const QString &candidate : {siblingSidecarPath(path), managedSidecarPath(id, musicDir())}) {
      const QString sidecar = readTextFile(candidate);
      if (!sidecar.trimmed().isEmpty()) {
        const ParsedLyrics parsed = parse(sidecar, duration);
        invalidatePendingFetch();
        saveToStore(id, sidecar, parsed.synced, "sidecar", dbOffset, dbPicked, dbSuppressed,
                    QDateTime::currentMSecsSinceEpoch());
        m_status.clear();
        m_error.clear();
        applyLoaded(sidecar, "sidecar", dbOffset, dbPicked, dbSuppressed);
        return;
      }
    }

    // priority 3: embedded audio tags (SYLT / USLT / LYRICS)
    const QString embedded = readEmbeddedLyrics(path);
    if (!embedded.trimmed().isEmpty()) {
      const ParsedLyrics parsed = parse(embedded, duration);
      invalidatePendingFetch();
      saveToStore(id, embedded, parsed.synced, "embedded", dbOffset, dbPicked, dbSuppressed,
                  QDateTime::currentMSecsSinceEpoch());
      m_status.clear();
      m_error.clear();
      applyLoaded(embedded, "embedded", dbOffset, dbPicked, dbSuppressed);
      return;
    }

    // empty state until online lookup completes or skipped
    if (dbSuppressed || dbPicked || !autoFetchEnabled() || privateMode()) {
      invalidatePendingFetch();
      m_status.clear();
      applyLoaded({}, {}, dbOffset, dbPicked, dbSuppressed);
      return;
    }

    const qint64 now = QDateTime::currentMSecsSinceEpoch();
    if (dbFetchedAt > 0 && (now - dbFetchedAt) < kNegativeCacheTtlMs) {
      invalidatePendingFetch();
      m_status = "No lyrics found";
      applyLoaded({}, {}, dbOffset, dbPicked, dbSuppressed);
      return;
    }

    applyLoaded({}, {}, dbOffset, dbPicked, dbSuppressed);
  } else {
    if (privateMode()) {
      invalidatePendingFetch();
      m_status.clear();
      m_error = "Private mode is enabled";
      emit changed();
      return;
    }
  }

  fetchOnlineForTrack(track, forceOnline, true);
}

void LyricsManager::reloadFromStore() {
  if (m_trackId.isEmpty()) return;
  const auto rows = s->rows("SELECT * FROM track_lyrics WHERE track=?", {m_trackId});
  if (rows.isEmpty()) {
    applyLoaded({}, {}, 0, false, false);
    return;
  }
  const auto row = rows.first().toMap();
  applyLoaded(row.value("lyrics").toString(), row.value("source").toString(), row.value("offsetMs").toInt(),
              row.value("picked").toBool(), row.value("suppressed").toBool());
}

void LyricsManager::onTrackMetadataUpdated(const QString &id) {
  if (!id.isEmpty() && id == m_trackId && !hasLyrics() && !m_picked && !m_suppressed)
    loadForCurrentTrack(false);
}

void LyricsManager::handleRateLimit(QNetworkReply *reply) {
  const int code = reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt();
  if (code != 429) return;
  bool ok = false;
  const int retrySec = reply->rawHeader("Retry-After").trimmed().toInt(&ok);
  const qint64 backoffMs = qint64(std::clamp(ok && retrySec > 0 ? retrySec : 30, 5, 300)) * 1000;
  rateLimitedUntilMs = QDateTime::currentMSecsSinceEpoch() + backoffMs;
}

void LyricsManager::fetchOnlineForTrack(const QVariantMap &track, bool force, bool allowFallbackSearch) {
  const QString id = track.value("id").toString();
  if (id.isEmpty()) return;
  if (privateMode() || (!force && !autoFetchEnabled())) {
    invalidatePendingFetch();
    m_status.clear();
    if (force && privateMode()) m_error = "Private mode is enabled";
    emit changed();
    return;
  }
  if (inFlightTracks.contains(id)) {
    if (!force || activeFetchForced) return;
    inFlightTracks.remove(id);
  }
  const qint64 now = QDateTime::currentMSecsSinceEpoch();
  if (!force && rateLimitedUntilMs > now) {
    m_loading = false;
    m_status = "Lyrics lookup paused briefly (rate limit)";
    emit changed();
    return;
  }

  const QString cleanTitle = cleanSongTitle(track.value("title").toString()).trimmed();
  const QString artist = cleanLookupArtist(track.value("artist").toString());
  const QString album = track.value("album").toString().trimmed();
  const int durSec = int(std::llround(track.value("duration").toDouble()));
  if (cleanTitle.isEmpty()) return;

  abortActiveFetch();

  const quint64 gen = ++fetchGeneration;
  inFlightTracks.insert(id);
  m_loading = true;
  activeFetchForced = force;
  m_error.clear();
  m_status = "Looking up lyrics…";
  emit changed();

  // try exact /api/get first when artist is known, otherwise jump straight to search
  if (artist.isEmpty()) {
    fetchFallbackSearch(track, gen, force);
    return;
  }

  QUrl url(apiBaseUrl + "/api/get");
  QUrlQuery q;
  q.addQueryItem("track_name", cleanTitle);
  q.addQueryItem("artist_name", artist);
  if (!album.isEmpty()) q.addQueryItem("album_name", album);
  if (durSec > 0) q.addQueryItem("duration", QString::number(durSec));
  url.setQuery(q);

  QNetworkRequest req(url);
  req.setRawHeader("User-Agent", lrclibUserAgent());
  req.setRawHeader("Accept", "application/json");
  req.setTransferTimeout(10000);

  auto *reply = ensureNet()->get(req);
  activeFetch = reply;
  connect(reply, &QNetworkReply::readyRead, reply, [reply] {
    if (reply->bytesAvailable() > kMaxLyricsResponseBytes) reply->abort();
  });
  connect(reply, &QNetworkReply::finished, this, [this, reply, track, id, gen, force, allowFallbackSearch] {
    if (activeFetch == reply) activeFetch = nullptr;
    const int httpCode = reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt();
    handleRateLimit(reply);
    const bool ok = (reply->error() == QNetworkReply::NoError && httpCode >= 200 && httpCode < 300);
    const QByteArray body = ok ? reply->readAll() : QByteArray();
    const QString netErr = reply->errorString();
    reply->deleteLater();
    scheduleNetCleanup();

    if (closing || gen != fetchGeneration || id != m_trackId) {
      inFlightTracks.remove(id);
      return;
    }

    if (privateMode() || (!force && !autoFetchEnabled())) {
      inFlightTracks.remove(id);
      m_loading = false;
      m_status.clear();
      if (force && privateMode()) m_error = "Private mode is enabled";
      emit changed();
      return;
    }

    if (ok && body.size() <= kMaxLyricsResponseBytes) {
      const QJsonObject obj = QJsonDocument::fromJson(body).object();
      const QString syncedStr = obj.value("syncedLyrics").toString().trimmed();
      const QString plainStr = obj.value("plainLyrics").toString().trimmed();
      const QString chosen = !syncedStr.isEmpty() ? syncedStr : plainStr;
      if (!chosen.isEmpty()) {
        const ParsedLyrics parsed = parse(chosen, m_trackDuration);
        if (isPlausible(parsed, m_trackDuration)) {
          inFlightTracks.remove(id);
          m_loading = false;
          activeFetchForced = false;
          m_status.clear();
          m_error.clear();
          if (saveToStore(id, chosen, parsed.synced, "lrclib", m_offsetMs, false, false,
                          QDateTime::currentMSecsSinceEpoch())) {
            applyLoaded(chosen, "lrclib", m_offsetMs, false, false);
          } else {
            m_error = "Could not save lyrics";
            emit changed();
          }
          return;
        }
      }
    }

    if (allowFallbackSearch && httpCode != 429) {
      fetchFallbackSearch(track, gen, force);
      return;
    }

    inFlightTracks.remove(id);
    m_loading = false;
    activeFetchForced = false;
    if (httpCode == 429) {
      m_error = "LRCLIB rate limit hit; try again shortly";
      m_status.clear();
    } else if (httpCode == 404 || ok) {
      // never wipe existing or user-picked lyrics on a forced refresh miss
      if (!force && m_rawText.trimmed().isEmpty() && !m_picked) {
        saveToStore(id, QStringLiteral(""), false, QStringLiteral(""), m_offsetMs, false, false,
                    QDateTime::currentMSecsSinceEpoch());
      }
      m_status = "No lyrics found";
      m_error.clear();
    } else {
      m_error = netErr.isEmpty() ? "Could not fetch lyrics" : netErr;
      m_status.clear();
    }
    emit changed();
  });
}

void LyricsManager::fetchFallbackSearch(const QVariantMap &track, quint64 generation, bool force) {
  const QString id = track.value("id").toString();
  if (closing || generation != fetchGeneration || id != m_trackId ||
      privateMode() || (!force && !autoFetchEnabled())) {
    inFlightTracks.remove(id);
    if (!closing && id == m_trackId && generation == fetchGeneration) {
      m_loading = false;
      m_status.clear();
      if (force && privateMode()) m_error = "Private mode is enabled";
      emit changed();
    }
    return;
  }
  const QString cleanTitle = cleanSongTitle(track.value("title").toString()).trimmed();
  const QString artist = cleanLookupArtist(track.value("artist").toString());

  QUrl url(apiBaseUrl + "/api/search");
  QUrlQuery q;
  q.addQueryItem("track_name", cleanTitle);
  if (!artist.isEmpty()) q.addQueryItem("artist_name", artist);
  url.setQuery(q);

  QNetworkRequest req(url);
  req.setRawHeader("User-Agent", lrclibUserAgent());
  req.setRawHeader("Accept", "application/json");
  req.setTransferTimeout(10000);

  auto *reply = ensureNet()->get(req);
  activeFetch = reply;
  connect(reply, &QNetworkReply::readyRead, reply, [reply] {
    if (reply->bytesAvailable() > kMaxLyricsResponseBytes) reply->abort();
  });
  connect(reply, &QNetworkReply::finished, this, [this, reply, id, cleanTitle, generation, force] {
    if (activeFetch == reply) activeFetch = nullptr;
    const int httpCode = reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt();
    handleRateLimit(reply);
    const bool ok = (reply->error() == QNetworkReply::NoError && httpCode >= 200 && httpCode < 300);
    const QByteArray body = ok ? reply->readAll() : QByteArray();
    const QString netErr = reply->errorString();
    reply->deleteLater();
    scheduleNetCleanup();
    inFlightTracks.remove(id);

    if (closing || generation != fetchGeneration || id != m_trackId) return;
    m_loading = false;
    activeFetchForced = false;

    if (privateMode() || (!force && !autoFetchEnabled())) {
      m_status.clear();
      if (force && privateMode()) m_error = "Private mode is enabled";
      emit changed();
      return;
    }

    if (!ok || body.size() > kMaxLyricsResponseBytes) {
      m_error = httpCode == 429 ? "LRCLIB rate limit hit; try again shortly"
                                : (netErr.isEmpty() ? "Could not search lyrics" : netErr);
      m_status.clear();
      emit changed();
      return;
    }

    const QJsonArray arr = QJsonDocument::fromJson(body).array();
    QString bestSynced, bestPlain;
    double bestSyncedScore = 1e9;
    double bestPlainDiff = 1e9;

    for (const auto &v : arr) {
      const QJsonObject obj = v.toObject();
      if (!titlesRoughlyMatch(cleanTitle, obj.value("trackName").toString())) continue;
      const double candDur = obj.value("duration").toDouble();
      const double durDiff = (m_trackDuration > 1.0 && candDur > 1.0) ? std::abs(candDur - m_trackDuration) : 0.0;
      if (m_trackDuration >= 30.0 && candDur >= 30.0 && durDiff > 15.0) continue;

      const QString syncedStr = obj.value("syncedLyrics").toString().trimmed();
      if (!syncedStr.isEmpty()) {
        const ParsedLyrics parsed = parse(syncedStr, m_trackDuration);
        if (isPlausible(parsed, m_trackDuration)) {
          const double score = timelineMisfit(parsed, m_trackDuration) + durDiff * 0.01;
          if (score < bestSyncedScore) {
            bestSyncedScore = score;
            bestSynced = syncedStr;
          }
        }
      }
      const QString plainStr = obj.value("plainLyrics").toString().trimmed();
      if (!plainStr.isEmpty() && durDiff < bestPlainDiff) {
        bestPlainDiff = durDiff;
        bestPlain = plainStr;
      }
    }

    const QString chosen = !bestSynced.isEmpty() ? bestSynced : bestPlain;
    if (!chosen.isEmpty()) {
      const ParsedLyrics parsed = parse(chosen, m_trackDuration);
      m_status.clear();
      m_error.clear();
      if (saveToStore(id, chosen, parsed.synced, "lrclib", m_offsetMs, false, false,
                      QDateTime::currentMSecsSinceEpoch())) {
        applyLoaded(chosen, "lrclib", m_offsetMs, false, false);
      } else {
        m_error = "Could not save lyrics";
        emit changed();
      }
    } else {
      // never wipe existing or user-picked lyrics on a forced refresh miss
      if (!force && m_rawText.trimmed().isEmpty() && !m_picked) {
        saveToStore(id, QStringLiteral(""), false, QStringLiteral(""), m_offsetMs, false, false,
                    QDateTime::currentMSecsSinceEpoch());
      }
      m_status = "No lyrics found";
      m_error.clear();
      emit changed();
    }
  });
}

int LyricsManager::findActiveLine(double positionMs) const {
  if (!m_synced || m_parsed.lines.isEmpty()) return -1;
  const double effectiveMs = positionMs - double(m_offsetMs + m_parsed.tagOffsetMs);
  int lo = 0, hi = int(m_parsed.lines.size()) - 1, ans = -1;
  while (lo <= hi) {
    const int mid = lo + (hi - lo) / 2;
    if (double(m_parsed.lines[mid].timeMs) <= effectiveMs + 35.0) {
      ans = mid;
      lo = mid + 1;
    } else {
      hi = mid - 1;
    }
  }
  return ans;
}

void LyricsManager::rescheduleTimer() {
  lineTimer.stop();
  if (!m_panelActive || !m_synced || m_parsed.lines.isEmpty() || !p || !p->loaded()) return;

  const double posMs = p->position() * 1000.0;
  const int idx = findActiveLine(posMs);
  if (idx != m_activeIndex) {
    m_activeIndex = idx;
    emit activeIndexChanged();
  }

  if (p->paused() || p->buffering()) return;
  const int nextIdx = idx + 1;
  if (nextIdx >= m_parsed.lines.size()) return;

  const double nextTargetMs = double(m_parsed.lines[nextIdx].timeMs + m_offsetMs + m_parsed.tagOffsetMs);
  const double rate = std::max(0.5, p->playbackRate());
  const int delayMs = std::clamp(int(std::ceil((nextTargetMs - posMs) / rate)) + 10, 25, 30000);
  lineTimer.setTimerType(delayMs < 1500 ? Qt::PreciseTimer : Qt::CoarseTimer);
  lineTimer.start(delayMs);
}

void LyricsManager::seekToLine(int index) {
  if (!p || !p->loaded() || !m_synced || index < 0 || index >= m_parsed.lines.size()) return;
  const double targetSec = std::max(0.0, double(m_parsed.lines[index].timeMs + m_offsetMs + m_parsed.tagOffsetMs) / 1000.0);
  p->seek(targetSec);
  if (m_activeIndex != index) {
    m_activeIndex = index;
    emit activeIndexChanged();
  }
  rescheduleTimer();
}

void LyricsManager::setOffsetMs(int ms) {
  const int clamped = std::clamp(ms, kMinOffsetMs, kMaxOffsetMs);
  if (clamped == m_offsetMs) return;
  if (!m_trackId.isEmpty() &&
      !saveToStore(m_trackId, m_rawText, m_synced, m_source, clamped, m_picked, m_suppressed,
                   QDateTime::currentMSecsSinceEpoch())) {
    m_error = "Could not save lyrics offset";
    emit changed();
    return;
  }
  m_offsetMs = clamped;
  emit changed();
  rescheduleTimer();
}

void LyricsManager::nudgeOffset(int deltaMs) { setOffsetMs(m_offsetMs + deltaMs); }

void LyricsManager::calibrateLineNow(int index) {
  if (!p || !p->loaded() || !m_synced || index < 0 || index >= m_parsed.lines.size()) return;
  const int posMs = int(std::llround(p->position() * 1000.0));
  const int targetOffset = posMs - (m_parsed.lines[index].timeMs + m_parsed.tagOffsetMs);
  setOffsetMs(targetOffset);
}

void LyricsManager::refresh() {
  if (m_trackId.isEmpty()) return;
  m_suppressed = false;
  loadForCurrentTrack(true);
}

void LyricsManager::clearSearch() {
  ++searchGeneration;
  abortActiveSearch();
  scheduleNetCleanup();
  if (!m_searchResults.isEmpty() || m_searching || !m_searchError.isEmpty()) {
    m_searchResults.clear();
    m_searching = false;
    m_searchError.clear();
    emit searchChanged();
  }
}

void LyricsManager::searchOnline(const QString &query, const QString &artist) {
  if (privateMode()) {
    m_searchError = "Private mode is enabled";
    m_searching = false;
    emit searchChanged();
    return;
  }
  const QString qText = query.trimmed();
  const QString aText = artist.trimmed();
  if (qText.isEmpty() && aText.isEmpty()) return;
  abortActiveSearch();

  const quint64 gen = ++searchGeneration;
  m_searching = true;
  m_searchError.clear();
  m_searchResults.clear();
  emit searchChanged();

  QUrl url(apiBaseUrl + "/api/search");
  QUrlQuery q;
  if (!aText.isEmpty()) {
    q.addQueryItem("track_name", qText);
    q.addQueryItem("artist_name", aText);
  } else {
    q.addQueryItem("q", qText);
  }
  url.setQuery(q);

  QNetworkRequest req(url);
  req.setRawHeader("User-Agent", lrclibUserAgent());
  req.setRawHeader("Accept", "application/json");
  req.setTransferTimeout(10000);

  auto *reply = ensureNet()->get(req);
  activeSearch = reply;
  connect(reply, &QNetworkReply::readyRead, reply, [reply] {
    if (reply->bytesAvailable() > kMaxLyricsResponseBytes) reply->abort();
  });
  connect(reply, &QNetworkReply::finished, this, [this, reply, gen] {
    if (activeSearch == reply) activeSearch = nullptr;
    const int httpCode = reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt();
    handleRateLimit(reply);
    const bool ok = (reply->error() == QNetworkReply::NoError && httpCode >= 200 && httpCode < 300);
    const QByteArray body = ok ? reply->readAll() : QByteArray();
    const QString netErr = reply->errorString();
    reply->deleteLater();
    scheduleNetCleanup();

    if (closing || gen != searchGeneration) return;
    m_searching = false;
    if (!ok || body.size() > kMaxLyricsResponseBytes) {
      m_searchError = httpCode == 429 ? "LRCLIB rate limit hit; wait a moment"
                                      : (netErr.isEmpty() ? "Search failed" : netErr);
      emit searchChanged();
      return;
    }

    QVariantList out;
    for (const auto &v : QJsonDocument::fromJson(body).array()) {
      const QJsonObject obj = v.toObject();
      const QString syncedStr = obj.value("syncedLyrics").toString().trimmed();
      const QString plainStr = obj.value("plainLyrics").toString().trimmed();
      if (syncedStr.isEmpty() && plainStr.isEmpty()) continue;
      out << QVariantMap{
          {"id", obj.value("id").toInt()},
          {"trackName", obj.value("trackName").toString()},
          {"artistName", obj.value("artistName").toString()},
          {"albumName", obj.value("albumName").toString()},
          {"duration", obj.value("duration").toDouble()},
          {"synced", !syncedStr.isEmpty()},
          {"syncedLyrics", syncedStr},
          {"plainLyrics", plainStr},
      };
    }
    m_searchResults = out;
    if (m_searchResults.isEmpty()) m_searchError = "No matching lyrics found";
    emit searchChanged();
  });
}

QString LyricsManager::writeEmbeddedLyricsGuarded(const QString &audioPath, const QString &lyricsText) {
  const QVariantMap token = beforeFileWrite ? beforeFileWrite({audioPath}) : QVariantMap{};
  const QString err = writeEmbeddedLyrics(audioPath, lyricsText);
  if (err.isEmpty() && s) {
    const QFileInfo updated(audioPath);
    const QString identity = fileIdentity(audioPath);
    if (updated.isFile() && !identity.isEmpty()) {
      if (!m_trackId.isEmpty() && audioPath == m_audioPath) {
        s->exec("UPDATE tracks SET size=?,mtime=?,identity=? WHERE id=?",
                {updated.size(), updated.lastModified().toMSecsSinceEpoch(), identity, m_trackId});
      } else {
        s->exec("UPDATE tracks SET size=?,mtime=?,identity=? WHERE path=?",
                {updated.size(), updated.lastModified().toMSecsSinceEpoch(), identity, audioPath});
      }
    }
  }
  if (afterFileWrite) afterFileWrite(token);
  return err;
}

void LyricsManager::pickSearchResult(int index) {
  if (m_trackId.isEmpty() || index < 0 || index >= m_searchResults.size()) return;
  const auto item = m_searchResults[index].toMap();
  const QString syncedStr = item.value("syncedLyrics").toString().trimmed();
  const QString plainStr = item.value("plainLyrics").toString().trimmed();
  const QString text = !syncedStr.isEmpty() ? syncedStr : plainStr;
  if (text.isEmpty()) return;

  invalidatePendingFetch();
  const ParsedLyrics parsed = parse(text, m_trackDuration);
  if (!saveToStore(m_trackId, text, parsed.synced, "lrclib", 0, true, false,
                   QDateTime::currentMSecsSinceEpoch())) {
    m_error = "Could not save lyrics";
    emit changed();
    return;
  }
  m_error.clear();
  m_status.clear();
  applyLoaded(text, "lrclib", 0, true, false);
  if (embedOnSaveEnabled() && !m_audioPath.isEmpty()) {
    const QString embedErr = writeEmbeddedLyricsGuarded(m_audioPath, text);
    if (!embedErr.isEmpty()) {
      m_error = embedErr;
      emit changed();
    }
  }
}

void LyricsManager::saveManualLyrics(const QString &text) {
  if (m_trackId.isEmpty()) return;
  invalidatePendingFetch();
  const QString trimmed = text.trimmed();
  const ParsedLyrics parsed = parse(trimmed, m_trackDuration);
  const QString src = trimmed.isEmpty() ? QStringLiteral("") : QStringLiteral("manual");
  if (!saveToStore(m_trackId, trimmed, parsed.synced, src, m_offsetMs, !trimmed.isEmpty(), false,
                   QDateTime::currentMSecsSinceEpoch())) {
    m_error = "Could not save lyrics";
    emit changed();
    return;
  }
  m_error.clear();
  m_status.clear();
  applyLoaded(trimmed, src, m_offsetMs, !trimmed.isEmpty(), false);
  if (embedOnSaveEnabled() && !m_audioPath.isEmpty() && !trimmed.isEmpty()) {
    const QString embedErr = writeEmbeddedLyricsGuarded(m_audioPath, trimmed);
    if (!embedErr.isEmpty()) {
      m_error = embedErr;
      emit changed();
    }
  }
}

void LyricsManager::clearLyrics(bool suppressAuto) {
  if (m_trackId.isEmpty()) return;
  invalidatePendingFetch();
  if (!saveToStore(m_trackId, QStringLiteral(""), false, QStringLiteral(""), 0, false, suppressAuto,
                   QDateTime::currentMSecsSinceEpoch())) {
    m_error = "Could not clear lyrics";
    emit changed();
    return;
  }
  m_error.clear();
  m_status.clear();
  applyLoaded(QStringLiteral(""), QStringLiteral(""), 0, false, suppressAuto);
}

void LyricsManager::setSuppressed(bool suppress) {
  if (m_trackId.isEmpty() || m_suppressed == suppress) return;
  if (suppress) invalidatePendingFetch();
  if (!saveToStore(m_trackId, m_rawText, m_synced, m_source, m_offsetMs, m_picked, suppress,
                   QDateTime::currentMSecsSinceEpoch())) {
    m_error = "Could not save lyrics preference";
    emit changed();
    return;
  }
  m_suppressed = suppress;
  emit changed();
}

QVariantMap LyricsManager::embedCurrentIntoFile() {
  if (m_trackId.isEmpty() || m_audioPath.isEmpty()) return {{"ok", false}, {"error", "No local song loaded"}};
  if (m_rawText.trimmed().isEmpty()) return {{"ok", false}, {"error", "No lyrics to embed"}};
  const QString err = writeEmbeddedLyricsGuarded(m_audioPath, m_rawText);
  if (!err.isEmpty()) return {{"ok", false}, {"error", err}};
  return {{"ok", true}, {"message", "Embedded lyrics into audio file"}};
}
