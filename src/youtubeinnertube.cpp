#include "youtubeinnertube.h"
#include "online.h"
#include "source.h"
#include <QDateTime>
#include <QJsonArray>
#include <QJsonDocument>
#include <QJsonObject>
#include <QNetworkRequest>
#include <QRegularExpression>
#include <QUrl>

namespace {
constexpr auto kVisionOsUserAgent =
    "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 "
    "(KHTML, like Gecko) Version/26.0 Safari/605.1.15";
constexpr auto kVisitorUrl = "https://www.youtube.com/youtubei/v1/visitor_id?prettyPrint=false";
constexpr auto kPlayerUrl = "https://www.youtube.com/youtubei/v1/player?prettyPrint=false";
constexpr qint64 kVisitorTtlMs = 45LL * 60LL * 1000LL;
constexpr int kMaxVisitorAttempts = 5;
constexpr qint64 kMaxInnerTubeResponseBytes = 8 * 1024 * 1024;

QString parseCodecFromMime(const QString &mime) {
  static const QRegularExpression rx("codecs\\s*=\\s*\"([^\"]+)\"");
  const auto m = rx.match(mime);
  return m.hasMatch() ? m.captured(1).trimmed() : QString();
}

QString extFromMime(const QString &mime) {
  const QString lower = mime.toLower();
  if (lower.startsWith("audio/webm")) return QStringLiteral("webm");
  if (lower.startsWith("audio/mp4")) return QStringLiteral("m4a");
  if (lower.startsWith("audio/ogg")) return QStringLiteral("ogg");
  return QStringLiteral("m4a");
}
} // namespace

YouTubeInnerTube::YouTubeInnerTube(QObject *parent)
    : QObject(parent),
      visitorEndpoint(QString::fromLatin1(kVisitorUrl)),
      playerEndpoint(QString::fromLatin1(kPlayerUrl)) {}

YouTubeInnerTube::~YouTubeInnerTube() { shutdown(); }

QString YouTubeInnerTube::userAgent() { return QString::fromLatin1(kVisionOsUserAgent); }

QByteArray YouTubeInnerTube::buildVisitorPayload() {
  QJsonObject client{
      {"clientName", "VISIONOS"},
      {"clientVersion", "1.02"},
      {"hl", "en"},
  };
  QJsonObject root{{"context", QJsonObject{{"client", client}}}};
  return QJsonDocument(root).toJson(QJsonDocument::Compact);
}

QByteArray YouTubeInnerTube::buildPlayerPayload(const QString &videoId, const QString &visitorData) {
  QJsonObject client{
      {"clientName", "VISIONOS"},
      {"clientVersion", "1.02"},
      {"deviceMake", "Apple"},
      {"deviceModel", "RealityDevice17,1"},
      {"userAgent", userAgent()},
      {"osName", "visionOS"},
      {"osVersion", "26.5.23O471"},
      {"hl", "en"},
      {"timeZone", "UTC"},
      {"utcOffsetMinutes", 0},
  };
  if (!visitorData.isEmpty()) client["visitorData"] = visitorData;
  QJsonObject root{
      {"context", QJsonObject{{"client", client}}},
      {"videoId", videoId},
      {"contentCheckOk", true},
      {"racyCheckOk", true},
  };
  return QJsonDocument(root).toJson(QJsonDocument::Compact);
}

YouTubeInnerTube::ParseResult YouTubeInnerTube::parsePlayerResponse(const QByteArray &json,
                                                                    const QString &videoId) {
  ParseResult res;
  const auto doc = QJsonDocument::fromJson(json);
  if (!doc.isObject()) return res;
  const auto root = doc.object();
  const auto playability = root.value("playabilityStatus").toObject();
  const QString status = playability.value("status").toString();

  if (status == "LIVE_STREAM_OFFLINE") {
    res.fatalError = QStringLiteral("Live streams are unsupported");
    return res;
  }
  if (status == "LOGIN_REQUIRED") {
    // age-gated videos never clear by rotating anonymous visitor tokens, so fall back right away
    const QString reason = playability.value("reason").toString();
    const bool ageGated = reason.contains("age", Qt::CaseInsensitive) ||
                          playability.contains("desktopLegacyAgeGateReason");
    if (!ageGated) res.needsVisitorRefresh = true;
    return res;
  }
  if (status != "OK") return res;

  const auto vd = root.value("videoDetails").toObject();
  if (vd.value("isLiveContent").toBool() || vd.value("isLive").toBool()) {
    res.fatalError = QStringLiteral("Live streams are unsupported");
    return res;
  }
  const QString returnedId = vd.value("videoId").toString();
  if (!returnedId.isEmpty() && returnedId != videoId) return res;

  const auto streaming = root.value("streamingData").toObject();
  const auto adaptive = streaming.value("adaptiveFormats").toArray();
  if (adaptive.isEmpty()) return res;

  // detect multi-language dub tracks so we keep the original default audio track
  bool hasDefaultAudioTrack = false;
  for (const auto &v : adaptive) {
    const auto obj = v.toObject();
    if (!obj.value("mimeType").toString().startsWith("audio/", Qt::CaseInsensitive)) continue;
    if (obj.value("audioTrack").toObject().value("audioIsDefault").toBool()) {
      hasDefaultAudioTrack = true;
      break;
    }
  }

  QVariantList normalizedFormats;
  QVariantMap bestFormat;
  int bestScore = -1;
  const QVariantMap headers{{"User-Agent", userAgent()}};

  for (const auto &v : adaptive) {
    const auto obj = v.toObject();
    const QString mime = obj.value("mimeType").toString();
    if (!mime.startsWith("audio/", Qt::CaseInsensitive)) continue;
    const QString url = obj.value("url").toString();
    if (!Source::http(url)) continue;

    if (hasDefaultAudioTrack && obj.contains("audioTrack")) {
      if (!obj.value("audioTrack").toObject().value("audioIsDefault").toBool()) continue;
    }

    const int itag = obj.value("itag").toInt();
    const qint64 avgBr = obj.value("averageBitrate").toInteger();
    const qint64 br = avgBr > 0 ? avgBr : obj.value("bitrate").toInteger();
    const qint64 contentLen = obj.value("contentLength").toString().toLongLong();
    const QString ext = extFromMime(mime);
    const QString codec = parseCodecFromMime(mime);
    const double kbps = br > 0 ? double(br) / 1000.0 : 0.0;

    QVariantMap fmt{
        {"format_id", QString::number(itag)},
        {"url", url},
        {"ext", ext},
        {"acodec", codec.isEmpty() ? ext : codec},
        {"vcodec", "none"},
        {"abr", kbps},
        {"tbr", kbps},
        {"filesize", contentLen},
        {"http_headers", headers},
        {"protocol", "https"},
    };
    normalizedFormats << fmt;

    // prefer opus 251 or high-bitrate opus/m4a (itag 140) over low-bitrate streams
    int score = int(kbps * 10.0);
    if (itag == 251) score += 50000;
    else if (ext == "webm" && kbps >= 90.0) score += 40000;
    else if (itag == 140) score += 35000;
    else if (ext == "m4a" && kbps >= 90.0) score += 30000;
    if (contentLen > 0) score += 1000;

    if (score > bestScore) {
      bestScore = score;
      bestFormat = fmt;
    }
  }

  if (bestFormat.isEmpty()) return res;

  QString bestThumb;
  int largestThumb = -1;
  QVariantList thumbs;
  for (const auto &tv : vd.value("thumbnail").toObject().value("thumbnails").toArray()) {
    const auto to = tv.toObject();
    const QString tu = to.value("url").toString();
    const int tw = to.value("width").toInt();
    if (!tu.isEmpty()) {
      thumbs << QVariantMap{{"url", tu}, {"width", tw}, {"height", to.value("height").toInt()}};
      if (tw > largestThumb) {
        largestThumb = tw;
        bestThumb = tu;
      }
    }
  }

  const QString uploader = vd.value("author").toString();
  QVariantMap details{
      {"id", videoId},
      {"provider", "youtube"},
      {"title", vd.value("title").toString()},
      {"uploader", uploader},
      {"channel", uploader},
      {"duration", vd.value("lengthSeconds").toString().toDouble()},
      {"webpage_url", "https://www.youtube.com/watch?v=" + videoId},
      {"thumbnail", bestThumb},
      {"thumbnails", thumbs},
      {"url", bestFormat.value("url")},
      {"ext", bestFormat.value("ext")},
      {"acodec", bestFormat.value("acodec")},
      {"vcodec", "none"},
      {"abr", bestFormat.value("abr")},
      {"tbr", bestFormat.value("tbr")},
      {"filesize", bestFormat.value("filesize")},
      {"format_id", bestFormat.value("format_id")},
      {"http_headers", headers},
      {"formats", normalizedFormats},
      {"requested_formats", QVariantList{bestFormat}},
      {"innertube", true},
  };
  res.details = Online::normalizeResult(details);
  res.ok = true;
  return res;
}

QNetworkAccessManager *YouTubeInnerTube::ensureNetwork() {
  if (!net) net = new QNetworkAccessManager(this);
  return net;
}

void YouTubeInnerTube::warmUp() {
  if (closing) return;
  const qint64 now = QDateTime::currentMSecsSinceEpoch();
  if (!cachedVisitor.isEmpty() && (now - visitorFetchedAt) < kVisitorTtlMs) return;
  fetchVisitor();
}

void YouTubeInnerTube::invalidateVisitor(const QString &expected) {
  if (expected.isEmpty() || cachedVisitor == expected) {
    cachedVisitor.clear();
    visitorFetchedAt = 0;
  }
}

void YouTubeInnerTube::setEndpoints(const QString &visitorUrl, const QString &playerUrl) {
  visitorEndpoint = visitorUrl;
  playerEndpoint = playerUrl;
}

void YouTubeInnerTube::setTimeouts(int visitorMs, int playerMs, int probeMs, int budgetMs) {
  visitorTimeoutMs = qMax(100, visitorMs);
  playerTimeoutMs = qMax(100, playerMs);
  probeTimeoutMs = qMax(100, probeMs);
  totalBudgetMs = qMax(200, budgetMs);
}

int YouTubeInnerTube::remainingBudgetMs(const Request &req) const {
  if (!req.started.isValid()) return totalBudgetMs;
  return int(qMax<qint64>(0, qint64(totalBudgetMs) - req.started.elapsed()));
}

void YouTubeInnerTube::clearConnectionsOnTimeout(QNetworkReply *reply) {
  // drop stale keep-alive sockets after sleep or wifi switches so the next attempt opens a fresh connection
  if (reply && reply->error() == QNetworkReply::TimeoutError && net)
    net->clearConnectionCache();
}

void YouTubeInnerTube::fetchVisitor(int timeoutMs) {
  if (closing || visitorReply) return;
  QNetworkRequest req{QUrl(visitorEndpoint)};
  req.setHeader(QNetworkRequest::ContentTypeHeader, "application/json");
  req.setRawHeader("User-Agent", kVisionOsUserAgent);
  const int limit = timeoutMs > 0 ? qMin(timeoutMs, visitorTimeoutMs) : visitorTimeoutMs;
  req.setTransferTimeout(qMax(100, limit));
  auto *reply = ensureNetwork()->post(req, buildVisitorPayload());
  visitorReply = reply;
  connect(reply, &QNetworkReply::readyRead, reply, [reply] {
    if (reply->bytesAvailable() > kMaxInnerTubeResponseBytes) reply->abort();
  });
  connect(reply, &QNetworkReply::finished, this, [this, reply] {
    if (visitorReply == reply) visitorReply = nullptr;
    const bool ok = (reply->error() == QNetworkReply::NoError);
    if (!ok) clearConnectionsOnTimeout(reply);
    const QByteArray bytes = ok ? reply->readAll() : QByteArray();
    reply->deleteLater();
    if (closing) return;
    if (ok) {
      const auto doc = QJsonDocument::fromJson(bytes);
      const QString vis = doc.object().value("responseContext").toObject().value("visitorData").toString();
      if (!vis.isEmpty()) {
        cachedVisitor = vis;
        visitorFetchedAt = QDateTime::currentMSecsSinceEpoch();
      }
    }
    const auto queued = std::move(waitingForVisitor);
    waitingForVisitor.clear();
    for (quint64 token : queued) {
      auto it = active.find(token);
      if (it == active.end()) continue;
      if (cachedVisitor.isEmpty() || it->rejectedVisitors.contains(cachedVisitor) || remainingBudgetMs(*it) < 150)
        finishRequest(token, {}, {}, true);
      else
        startPlayerRequest(token);
    }
  });
}

quint64 YouTubeInnerTube::extract(const QString &videoId, Callback callback) {
  if (closing) return 0;
  const quint64 token = ++nextToken;
  Request req{videoId, std::move(callback), nullptr, {}, {}, {}, {}, 0};
  req.started.start();
  active.insert(token, std::move(req));
  const qint64 now = QDateTime::currentMSecsSinceEpoch();
  if (!cachedVisitor.isEmpty() && (now - visitorFetchedAt) < kVisitorTtlMs) {
    startPlayerRequest(token);
  } else {
    waitingForVisitor.append(token);
    fetchVisitor(totalBudgetMs);
  }
  return token;
}

void YouTubeInnerTube::retryWithFreshVisitor(quint64 token, const QString &failedVisitor) {
  auto it = active.find(token);
  if (it == active.end() || closing) return;
  if (!failedVisitor.isEmpty()) {
    it->rejectedVisitors.insert(failedVisitor);
    invalidateVisitor(failedVisitor);
  } else {
    invalidateVisitor();
  }
  it->pendingDetails.clear();
  const int rem = remainingBudgetMs(*it);
  if (++it->attempts >= kMaxVisitorAttempts || rem < 200) {
    finishRequest(token, {}, {}, true);
    return;
  }
  const qint64 now = QDateTime::currentMSecsSinceEpoch();
  if (!cachedVisitor.isEmpty() && !it->rejectedVisitors.contains(cachedVisitor) &&
      (now - visitorFetchedAt) < kVisitorTtlMs) {
    startPlayerRequest(token);
  } else {
    if (!waitingForVisitor.contains(token)) waitingForVisitor.append(token);
    fetchVisitor(rem);
  }
}

void YouTubeInnerTube::startPlayerRequest(quint64 token) {
  auto it = active.find(token);
  if (it == active.end() || closing) return;
  const int rem = remainingBudgetMs(*it);
  if (rem < 150) {
    finishRequest(token, {}, {}, true);
    return;
  }
  const QString usedVisitor = cachedVisitor;
  it->visitorUsed = usedVisitor;
  QNetworkRequest req{QUrl(playerEndpoint)};
  req.setHeader(QNetworkRequest::ContentTypeHeader, "application/json");
  req.setRawHeader("User-Agent", kVisionOsUserAgent);
  if (!usedVisitor.isEmpty()) req.setRawHeader("X-Goog-Visitor-Id", usedVisitor.toUtf8());
  req.setTransferTimeout(qMin(playerTimeoutMs, rem));
  auto *reply = ensureNetwork()->post(req, buildPlayerPayload(it->videoId, usedVisitor));
  it->reply = reply;
  connect(reply, &QNetworkReply::readyRead, reply, [reply] {
    if (reply->bytesAvailable() > kMaxInnerTubeResponseBytes) reply->abort();
  });
  connect(reply, &QNetworkReply::finished, this, [this, token, reply, usedVisitor] {
    auto cur = active.find(token);
    const bool ok = (reply->error() == QNetworkReply::NoError);
    if (!ok) clearConnectionsOnTimeout(reply);
    const QByteArray bytes = ok ? reply->readAll() : QByteArray();
    reply->deleteLater();
    if (cur == active.end() || closing) return;
    if (cur->reply == reply) cur->reply = nullptr;
    if (!ok || bytes.isEmpty()) {
      finishRequest(token, {}, {}, true);
      return;
    }
    const auto parsed = parsePlayerResponse(bytes, cur->videoId);
    if (!parsed.fatalError.isEmpty()) {
      finishRequest(token, {}, parsed.fatalError, false);
      return;
    }
    if (parsed.needsVisitorRefresh) {
      retryWithFreshVisitor(token, usedVisitor);
      return;
    }
    if (parsed.ok) {
      cur->pendingDetails = parsed.details;
      startProbeRequest(token);
      return;
    }
    finishRequest(token, {}, {}, true);
  });
}

void YouTubeInnerTube::startProbeRequest(quint64 token) {
  auto it = active.find(token);
  if (it == active.end() || closing) return;
  const int rem = remainingBudgetMs(*it);
  if (rem < 150) {
    finishRequest(token, {}, {}, true);
    return;
  }
  const QString streamUrl = it->pendingDetails.value("url").toString();
  const QString usedVisitor = it->visitorUsed;
  if (streamUrl.isEmpty()) {
    finishRequest(token, {}, {}, true);
    return;
  }
  // verify the googlevideo url with a zero-body HEAD probe so a/b po-token buckets (403) rotate immediately
  QNetworkRequest req{QUrl(streamUrl)};
  req.setRawHeader("User-Agent", kVisionOsUserAgent);
  req.setRawHeader("Accept-Encoding", "identity");
  req.setAttribute(QNetworkRequest::RedirectPolicyAttribute, QNetworkRequest::NoLessSafeRedirectPolicy);
  req.setTransferTimeout(qMin(probeTimeoutMs, rem));
  auto *reply = ensureNetwork()->head(req);
  it->reply = reply;
  connect(reply, &QNetworkReply::finished, this, [this, token, reply, usedVisitor] {
    auto cur = active.find(token);
    const int status = reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt();
    if (status == 0) clearConnectionsOnTimeout(reply);
    reply->deleteLater();
    if (cur == active.end() || closing) return;
    if (cur->reply == reply) cur->reply = nullptr;
    if (status == 403 || status == 410) {
      retryWithFreshVisitor(token, usedVisitor);
      return;
    }
    if ((status >= 200 && status < 300) || status == 405) {
      const QVariantMap details = cur->pendingDetails;
      finishRequest(token, details, {}, false);
      return;
    }
    finishRequest(token, {}, {}, true);
  });
}

void YouTubeInnerTube::finishRequest(quint64 token, const QVariantMap &details,
                                     const QString &fatalError, bool fallback) {
  auto it = active.find(token);
  if (it == active.end()) return;
  auto cb = std::move(it->callback);
  active.erase(it);
  if (cb) cb(details, fatalError, fallback);
}

void YouTubeInnerTube::cancel(quint64 token) {
  auto it = active.find(token);
  if (it == active.end()) return;
  auto *reply = it->reply;
  active.erase(it);
  waitingForVisitor.removeAll(token);
  if (reply) {
    reply->disconnect(this);
    reply->abort();
    reply->deleteLater();
  }
}

void YouTubeInnerTube::shutdown() {
  if (closing) return;
  closing = true;
  waitingForVisitor.clear();
  if (visitorReply) {
    visitorReply->disconnect(this);
    visitorReply->abort();
    visitorReply->deleteLater();
    visitorReply = nullptr;
  }
  const auto tokens = active.keys();
  for (quint64 token : tokens) {
    if (auto *reply = active.value(token).reply) {
      reply->disconnect(this);
      reply->abort();
      reply->deleteLater();
    }
  }
  active.clear();
  if (net) {
    net->deleteLater();
    net = nullptr;
  }
}
