#include "scrobbler.h"
#include <QCryptographicHash>
#include <QDateTime>
#include <QHostAddress>
#include <QJsonArray>
#include <QJsonDocument>
#include <QJsonObject>
#include <QNetworkReply>
#include <QNetworkRequest>
#include <QUrl>
#include <QUrlQuery>

Scrobbler::Scrobbler(Store *store, QObject *parent) : QObject(parent), s(store) {
  if (s) s->exec("CREATE TABLE IF NOT EXISTS scrobble_queue(id INTEGER PRIMARY KEY AUTOINCREMENT,service TEXT NOT NULL,title TEXT NOT NULL,artist TEXT NOT NULL,album TEXT NOT NULL DEFAULT '',duration INTEGER NOT NULL DEFAULT 0,listenedAt INTEGER NOT NULL,attempts INTEGER NOT NULL DEFAULT 0)");
  retryTimer.setSingleShot(true);
  retryTimer.setTimerType(Qt::CoarseTimer);
  retryTimer.setInterval(60000);
  connect(&retryTimer, &QTimer::timeout, this, &Scrobbler::flushQueue);
  reloadSettings();
}

namespace {
// strip newlines and control chars so a messy pasted token can never smuggle extra HTTP headers
QString sanitizeHeaderToken(QString raw) {
  QString out;
  out.reserve(raw.size());
  for (const QChar c : raw.trimmed()) {
    if (c.unicode() >= 0x20 && c.unicode() != 0x7F) out.append(c);
  }
  return out;
}

bool isPrivateOrLoopbackHost(const QString &host) {
  QString lower = host.trimmed().toLower();
  if (lower.startsWith('[') && lower.endsWith(']')) lower = lower.mid(1, lower.size() - 2);
  if (lower == "localhost" || lower == "::1") return true;
  // allow local lan hostnames like maloja.local or single-label docker/lan names over http (never dotless ipv6)
  if ((!lower.contains('.') && !lower.contains(':')) || lower.endsWith(".local") ||
      lower.endsWith(".lan") || lower.endsWith(".home") || lower.endsWith(".internal"))
    return true;
  QHostAddress addr;
  if (!addr.setAddress(lower)) return false;
  if (addr.isLoopback()) return true;
  if (addr.protocol() == QAbstractSocket::IPv4Protocol) {
    const quint32 ip = addr.toIPv4Address();
    return (ip >> 24) == 10 || ((ip >> 20) == (172u << 4 | 1u)) || ((ip >> 16) == (192u << 8 | 168u));
  }
  if (addr.protocol() == QAbstractSocket::IPv6Protocol) {
    const auto b = addr.toIPv6Address();
    return (b[0] & 0xfe) == 0xfc || (b[0] == 0xfe && (b[1] & 0xc0) == 0x80);
  }
  return false;
}

QByteArray scrobblerUserAgent() {
  return QByteArray("SillyPlayer/") + QByteArray(SILLYPLAYER_VERSION);
}

QString extractApiMessage(const QJsonObject &obj) {
  const QString msg = obj.value("message").toString().trimmed();
  if (!msg.isEmpty()) return msg;
  return obj.value("error").toString().trimmed();
}
} // namespace

QString Scrobbler::sanitizeToken(const QString &raw) {
  QString clean = sanitizeHeaderToken(raw);
  // users often copy "Token <uuid>" from docs or other clients so strip the redundant prefix
  if (clean.startsWith("token ", Qt::CaseInsensitive))
    clean = clean.mid(6).trimmed();
  return clean;
}

QString Scrobbler::normalizeBaseUrl(const QString &raw) {
  QString url = raw.trimmed();
  if (url.isEmpty()) return "https://api.listenbrainz.org";
  while (url.endsWith('/')) url.chop(1);
  if (!url.contains("://")) url.prepend("https://");
  QUrl parsed(url);
  if (!parsed.isValid() || parsed.host().isEmpty() || !parsed.userInfo().isEmpty())
    return "https://api.listenbrainz.org";
  const QString scheme = parsed.scheme().toLower();
  if (scheme != "https" && scheme != "http") return "https://api.listenbrainz.org";
  const QString hostLower = parsed.host().toLower();
  // map the main website url people copy from their browser to the actual api host
  if (hostLower == "listenbrainz.org" || hostLower == "www.listenbrainz.org") {
    parsed.setScheme("https");
    parsed.setHost("api.listenbrainz.org");
    parsed.setPath(QString());
  } else if (scheme == "http" && !isPrivateOrLoopbackHost(parsed.host())) {
    // require HTTPS for remote scrobble servers so user tokens never traverse the internet in plaintext
    parsed.setScheme("https");
  }
  parsed.setQuery(QString());
  parsed.setFragment(QString());
  QString path = parsed.path();
  while (path.endsWith('/')) path.chop(1);
  // strip accidental api endpoint suffixes people paste from maloja/koito/listenbrainz guides
  for (const QString &suffix : QStringList{"/1/submit-listens", "/1/validate-token", "/1"}) {
    if (path.endsWith(suffix, Qt::CaseInsensitive)) {
      path.chop(suffix.size());
      break;
    }
  }
  while (path.endsWith('/')) path.chop(1);
  parsed.setPath(path);
  QString clean = parsed.toString(QUrl::RemoveFragment);
  while (clean.endsWith('/')) clean.chop(1);
  return clean;
}

QByteArray Scrobbler::buildListenBrainzPayload(const QList<ScrobbleTrack> &tracks, bool playingNow) {
  QJsonArray list;
  for (const auto &t : tracks) {
    QJsonObject extra{{"media_player", "SillyPlayer"}, {"submission_client", "SillyPlayer"}};
    if (t.durationSec > 0) extra["duration"] = t.durationSec;
    QJsonObject meta{{"artist_name", t.artist.trimmed().isEmpty() ? QString("Unknown artist") : t.artist.trimmed()},
                     {"track_name", t.title.trimmed()}, {"additional_info", extra}};
    if (!t.album.trimmed().isEmpty()) meta["release_name"] = t.album.trimmed();
    QJsonObject entry{{"track_metadata", meta}};
    if (!playingNow && t.listenedAtSec > 0) entry["listened_at"] = qint64(t.listenedAtSec);
    list.append(entry);
  }
  return QJsonDocument(QJsonObject{{"listen_type", playingNow ? "playing_now" : (tracks.size() > 1 ? "import" : "single")}, {"payload", list}})
      .toJson(QJsonDocument::Compact);
}

QString Scrobbler::signLastFmParams(const QMap<QString, QString> &params, const QString &secret) {
  // QMap iterates in sorted UTF-16 order matching lastfm alphabetical signing rule
  QString base;
  for (auto it = params.cbegin(); it != params.cend(); ++it)
    if (it.key() != "format" && it.key() != "callback") base += it.key() + it.value();
  return QString::fromLatin1(QCryptographicHash::hash((base + secret).toUtf8(), QCryptographicHash::Md5).toHex());
}

QNetworkRequest Scrobbler::lbRequest(const QString &path, int timeoutMs, bool withJsonBody) const {
  QNetworkRequest req{QUrl(lbBaseUrl + path)};
  if (withJsonBody) req.setHeader(QNetworkRequest::ContentTypeHeader, "application/json");
  req.setRawHeader("Accept", "application/json");
  req.setRawHeader("User-Agent", scrobblerUserAgent());
  req.setRawHeader("Authorization", ("Token " + lbToken).toUtf8());
  // disable automatic redirects so Authorization headers can never be forwarded to a different host
  req.setAttribute(QNetworkRequest::RedirectPolicyAttribute, QNetworkRequest::ManualRedirectPolicy);
  // keep single-shot api calls on http/1.1 so qt 6.4 schannel on windows never hits http/2 alpn failures
  req.setAttribute(QNetworkRequest::Http2AllowedAttribute, false);
  req.setTransferTimeout(timeoutMs);
  return req;
}

QNetworkAccessManager *Scrobbler::netManager() {
  if (!net) net = new QNetworkAccessManager(this);
  return net;
}

void Scrobbler::releaseNetwork() {
  if (!net || m_lbBusy || m_lfmBusy || lbFlushing || lfmFlushing) return;
  net->clearConnectionCache();
  net->clearAccessCache();
  if (!lbReady() && !lfmReady()) {
    net->deleteLater();
    net = nullptr;
  }
}

QNetworkReply *Scrobbler::postLastFm(QMap<QString, QString> params, int timeoutMs) {
  params["api_sig"] = signLastFmParams(params, lfmApiSecret);
  params["format"] = "json";
  // percent-encode explicitly so '+' becomes '%2B' and never decodes as a space in form data
  QByteArray body;
  for (auto it = params.cbegin(); it != params.cend(); ++it) {
    if (!body.isEmpty()) body.append('&');
    body.append(QUrl::toPercentEncoding(it.key()));
    body.append('=');
    body.append(QUrl::toPercentEncoding(it.value()));
  }
  QNetworkRequest req{QUrl("https://ws.audioscrobbler.com/2.0/")};
  req.setHeader(QNetworkRequest::ContentTypeHeader, "application/x-www-form-urlencoded");
  req.setRawHeader("Accept", "application/json");
  req.setRawHeader("User-Agent", scrobblerUserAgent());
  req.setAttribute(QNetworkRequest::RedirectPolicyAttribute, QNetworkRequest::NoLessSafeRedirectPolicy);
  req.setAttribute(QNetworkRequest::Http2AllowedAttribute, false);
  req.setTransferTimeout(timeoutMs);
  return netManager()->post(req, body);
}

void Scrobbler::dropQueued(const QList<qint64> &ids) {
  if (!s || ids.isEmpty()) return;
  const bool tx = s->db().transaction();
  for (qint64 id : ids) s->exec("DELETE FROM scrobble_queue WHERE id=?", {id});
  if (tx) s->db().commit();
  emit queueChanged();
}

void Scrobbler::reloadSettings() {
  if (!s) return;
  privateMode = s->setting("privateMode", false).toBool();
  lbEnabled = s->setting("listenBrainzEnabled", false).toBool();
  lbToken = sanitizeToken(s->setting("listenBrainzToken", "").toString());
  lbBaseUrl = normalizeBaseUrl(s->setting("listenBrainzUrl", "https://api.listenbrainz.org").toString());
  lfmEnabled = s->setting("lastFmEnabled", false).toBool();
  lfmApiKey = sanitizeHeaderToken(s->setting("lastFmApiKey", "").toString());
  lfmApiSecret = sanitizeHeaderToken(s->setting("lastFmApiSecret", "").toString());
  lfmSessionKey = sanitizeHeaderToken(s->setting("lastFmSessionKey", "").toString());
  if (privateMode) {
    retryTimer.stop();
  } else if (queuedCount() > 0 && (lbReady() || lfmReady())) {
    QTimer::singleShot(1500, this, &Scrobbler::flushQueue);
  }
}

int Scrobbler::queuedCount() const {
  return s ? s->rows("SELECT COUNT(*) AS n FROM scrobble_queue").value(0).toMap().value("n").toInt() : 0;
}

bool Scrobbler::hasQueued(const QString &service) const {
  return s && !s->rows("SELECT 1 FROM scrobble_queue WHERE service=? LIMIT 1", {service}).isEmpty();
}

void Scrobbler::setStatus(const QString &text) {
  m_status = text;
  emit statusChanged();
}

void Scrobbler::setLbStatus(const QString &text, bool isError) {
  m_lbStatus = text;
  m_lbError = isError;
  m_status = text;
  emit statusChanged();
}

void Scrobbler::setLfmStatus(const QString &text, bool isError) {
  m_lfmStatus = text;
  m_lfmError = isError;
  m_status = text;
  emit statusChanged();
}

void Scrobbler::notifyNowPlaying(const ScrobbleTrack &track) {
  if (privateMode || track.title.trimmed().isEmpty()) return;
  if (lbReady()) {
    auto *r = netManager()->post(lbRequest("/1/submit-listens", 10000), buildListenBrainzPayload({track}, true));
    connect(r, &QNetworkReply::finished, r, &QObject::deleteLater);
  }
  if (lfmReady()) {
    QMap<QString, QString> p{{"method", "track.updateNowPlaying"}, {"api_key", lfmApiKey}, {"sk", lfmSessionKey},
                             {"artist", track.artist.trimmed().isEmpty() ? QString("Unknown artist") : track.artist.trimmed()},
                             {"track", track.title.trimmed()}};
    if (!track.album.trimmed().isEmpty()) p["album"] = track.album.trimmed();
    if (track.durationSec > 0) p["duration"] = QString::number(track.durationSec);
    auto *r = postLastFm(p, 10000);
    connect(r, &QNetworkReply::finished, r, &QObject::deleteLater);
  }
}

void Scrobbler::enqueueScrobble(const ScrobbleTrack &track) {
  if (!s || privateMode || track.title.trimmed().isEmpty()) return;
  const qint64 ts = track.listenedAtSec > 0 ? track.listenedAtSec : QDateTime::currentSecsSinceEpoch();
  const QString artist = track.artist.trimmed().isEmpty() ? QString("Unknown artist") : track.artist.trimmed();
  QStringList services;
  if (lbReady()) services << "listenbrainz";
  if (lfmReady()) services << "lastfm";
  if (services.isEmpty()) return;
  for (const auto &svc : services)
    s->exec("INSERT INTO scrobble_queue(service,title,artist,album,duration,listenedAt,attempts) VALUES(?,?,?,?,?,?,0)",
            {svc, track.title.trimmed(), artist, track.album.trimmed(), track.durationSec, ts});
  // keep the offline queue bounded at 2000 entries matching android
  s->exec("DELETE FROM scrobble_queue WHERE id NOT IN (SELECT id FROM scrobble_queue ORDER BY id DESC LIMIT 2000)");
  emit queueChanged();
  flushQueue();
}

void Scrobbler::flushQueue() {
  if (privateMode) return;
  flushListenBrainz();
  flushLastFm();
}

void Scrobbler::flushListenBrainz() {
  if (!s || privateMode || lbFlushing || !lbReady()) return;
  const auto rows = s->rows("SELECT id,title,artist,album,duration,listenedAt FROM scrobble_queue WHERE service='listenbrainz' ORDER BY id ASC LIMIT 50");
  if (rows.isEmpty()) return;
  lbFlushing = true;
  QList<qint64> ids;
  QList<ScrobbleTrack> batch;
  for (const auto &v : rows) {
    const auto r = v.toMap();
    ids << r["id"].toLongLong();
    batch << ScrobbleTrack{r["title"].toString(), r["artist"].toString(), r["album"].toString(), r["duration"].toInt(), r["listenedAt"].toLongLong()};
  }
  auto *reply = netManager()->post(lbRequest("/1/submit-listens"), buildListenBrainzPayload(batch, false));
  connect(reply, &QNetworkReply::finished, this, [this, reply, ids, batch] {
    reply->deleteLater();
    const int status = reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt();
    if (reply->error() == QNetworkReply::NoError && status >= 200 && status < 300) {
      dropQueued(ids);
      lbFlushing = false;
      if (m_lbError) setLbStatus("", false);
      if (!privateMode && hasQueued("listenbrainz")) QTimer::singleShot(300, this, &Scrobbler::flushListenBrainz);
    } else if (status == 400) {
      if (batch.size() <= 1) {
        dropQueued(ids);
        lbFlushing = false;
        if (!privateMode && hasQueued("listenbrainz")) QTimer::singleShot(300, this, &Scrobbler::flushListenBrainz);
      } else {
        // retry entries individually so one malformed listen never drops the other 49
        flushListenBrainzSingle(ids, batch, 0);
      }
    } else if (status == 401) {
      lbFlushing = false;
      setLbStatus("ListenBrainz token rejected - check your token in Settings", true);
    } else {
      lbFlushing = false;
      if (!privateMode && !retryTimer.isActive()) retryTimer.start(60000);
    }
  });
}

void Scrobbler::flushListenBrainzSingle(const QList<qint64> &ids, const QList<ScrobbleTrack> &tracks, int idx) {
  if (!s || privateMode || !lbReady()) {
    lbFlushing = false;
    return;
  }
  if (idx >= ids.size() || idx >= tracks.size()) {
    lbFlushing = false;
    if (!privateMode && hasQueued("listenbrainz")) QTimer::singleShot(300, this, &Scrobbler::flushListenBrainz);
    return;
  }
  auto *reply = netManager()->post(lbRequest("/1/submit-listens"), buildListenBrainzPayload({tracks[idx]}, false));
  connect(reply, &QNetworkReply::finished, this, [this, reply, ids, tracks, idx] {
    reply->deleteLater();
    const int status = reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt();
    if ((reply->error() == QNetworkReply::NoError && status >= 200 && status < 300) || status == 400) {
      dropQueued({ids[idx]});
      flushListenBrainzSingle(ids, tracks, idx + 1);
    } else if (status == 401) {
      lbFlushing = false;
      setLbStatus("ListenBrainz token rejected - check your token in Settings", true);
    } else {
      lbFlushing = false;
      if (!privateMode && !retryTimer.isActive()) retryTimer.start(60000);
    }
  });
}

void Scrobbler::flushLastFm() {
  if (!s || privateMode || lfmFlushing || !lfmReady()) return;
  const auto rows = s->rows("SELECT id,title,artist,album,duration,listenedAt FROM scrobble_queue WHERE service='lastfm' ORDER BY id ASC LIMIT 50");
  if (rows.isEmpty()) return;
  lfmFlushing = true;
  QList<qint64> ids;
  QMap<QString, QString> p{{"method", "track.scrobble"}, {"api_key", lfmApiKey}, {"sk", lfmSessionKey}};
  for (int i = 0; i < rows.size(); ++i) {
    const auto r = rows[i].toMap();
    const QString idx = QString("[%1]").arg(i);
    ids << r["id"].toLongLong();
    p["artist" + idx] = r["artist"].toString();
    p["track" + idx] = r["title"].toString();
    p["timestamp" + idx] = QString::number(r["listenedAt"].toLongLong());
    if (!r["album"].toString().isEmpty()) p["album" + idx] = r["album"].toString();
    if (r["duration"].toInt() > 0) p["duration" + idx] = QString::number(r["duration"].toInt());
  }
  auto *reply = postLastFm(p);
  connect(reply, &QNetworkReply::finished, this, [this, reply, ids] {
    reply->deleteLater();
    lfmFlushing = false;
    const auto obj = QJsonDocument::fromJson(reply->readAll()).object();
    const int err = obj.contains("error") ? obj.value("error").toInt(-1) : 0;
    // require an actual scrobbles payload so captive portal html 200 replies never drop queued plays
    if (reply->error() == QNetworkReply::NoError && err == 0 && obj.contains("scrobbles")) {
      dropQueued(ids);
      if (m_lfmError) setLfmStatus("", false);
      if (!privateMode && hasQueued("lastfm")) QTimer::singleShot(300, this, &Scrobbler::flushLastFm);
    } else if (err == 9) {
      setLfmStatus("Last.fm session expired - reconnect in Settings", true);
    } else if (err == 4 || err == 10 || err == 26) {
      const QString msg = extractApiMessage(obj);
      setLfmStatus(msg.isEmpty() ? "Last.fm credentials rejected - check Settings" : msg, true);
    } else if (!privateMode && !retryTimer.isActive()) {
      retryTimer.start(60000);
    }
  });
}

void Scrobbler::testListenBrainz() {
  if (m_lbBusy) return;
  reloadSettings();
  if (lbToken.isEmpty()) { setLbStatus("Paste your ListenBrainz user token first", true); return; }
  m_lbBusy = true;
  setLbStatus("Verifying ListenBrainz token…", false);
  auto *reply = netManager()->get(lbRequest("/1/validate-token", 10000, false));
  connect(reply, &QNetworkReply::finished, this, [this, reply] {
    reply->deleteLater();
    m_lbBusy = false;
    const int httpCode = reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt();
    const QByteArray raw = reply->readAll();
    const auto obj = QJsonDocument::fromJson(raw).object();
    if (reply->error() == QNetworkReply::NoError && obj.value("valid").toBool()) {
      const QString user = obj.value("user_name").toString().trimmed();
      setLbStatus(user.isEmpty() ? "ListenBrainz token is valid" : "Connected to ListenBrainz as " + user, false);
    } else {
      const QString msg = extractApiMessage(obj);
      QString detail;
      if (!msg.isEmpty()) detail = msg;
      else if (httpCode > 0) detail = QString("ListenBrainz check failed (HTTP %1)").arg(httpCode);
      else detail = "ListenBrainz check failed: " + reply->errorString();
      emit errorLogged(QString("listenbrainz verify (%1): http=%2 err=%3 detail=%4")
                           .arg(lbBaseUrl).arg(httpCode).arg(int(reply->error())).arg(detail));
      setLbStatus(detail, true);
    }
  });
}

void Scrobbler::authenticateLastFm(const QString &username, const QString &password) {
  if (m_lfmBusy) return;
  reloadSettings();
  if (lfmApiKey.isEmpty() || lfmApiSecret.isEmpty()) { setLfmStatus("Enter your Last.fm API key and shared secret first", true); return; }
  if (username.trimmed().isEmpty() || password.isEmpty()) { setLfmStatus("Enter your Last.fm username and password", true); return; }
  m_lfmBusy = true;
  setLfmStatus("Connecting to Last.fm…", false);
  auto *reply = postLastFm({{"method", "auth.getMobileSession"}, {"api_key", lfmApiKey},
                            {"username", username.trimmed()}, {"password", password}});
  connect(reply, &QNetworkReply::finished, this, [this, reply] {
    reply->deleteLater();
    m_lfmBusy = false;
    const int httpCode = reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt();
    const auto obj = QJsonDocument::fromJson(reply->readAll()).object();
    const auto sess = obj.value("session").toObject();
    const QString key = sess.value("key").toString(), name = sess.value("name").toString();
    if (reply->error() == QNetworkReply::NoError && !key.isEmpty()) {
      if (s) { s->setSetting("lastFmSessionKey", key); s->setSetting("lastFmUsername", name); s->setSetting("lastFmEnabled", true); }
      reloadSettings();
      emit credentialsChanged();
      setLfmStatus("Connected to Last.fm as " + name, false);
    } else {
      const QString msg = extractApiMessage(obj);
      QString detail;
      if (!msg.isEmpty()) detail = msg;
      else if (httpCode > 0) detail = QString("Last.fm auth failed (HTTP %1)").arg(httpCode);
      else detail = "Last.fm auth failed: " + reply->errorString();
      emit errorLogged(QString("lastfm auth: http=%1 err=%2 detail=%3")
                           .arg(httpCode).arg(int(reply->error())).arg(detail));
      setLfmStatus(detail, true);
    }
  });
}

void Scrobbler::disconnectLastFm() {
  if (s) { s->setSetting("lastFmSessionKey", ""); s->setSetting("lastFmUsername", ""); s->setSetting("lastFmEnabled", false); }
  reloadSettings();
  emit credentialsChanged();
  setLfmStatus("Disconnected from Last.fm", false);
}
