#include "sync.h"
#include "sync_internal.h"
#include "platformfiles.h"
#include <QBuffer>
#include <QCryptographicHash>
#include <QDateTime>
#include <QDir>
#include <QFile>
#include <QFileInfo>
#include <QHostInfo>
#include <QJsonArray>
#include <QJsonDocument>
#include <QJsonObject>
#include <QRegularExpression>
#include <QSaveFile>
#include <QScopeGuard>
#include <QSqlError>
#include <QSqlQuery>
#include <QSslCipher>
#include <QSslSocket>
#include <QTcpSocket>
#include <QTimer>
#include <QUrl>
#include <QUrlQuery>
#include <QtConcurrent>
#include <algorithm>
#include <climits>
#include <cstring>
#include <openssl/crypto.h>
#include <stdexcept>
#include <zlib.h>

using namespace SyncInternal;
QByteArray SyncManager::gzipCompress(const QByteArray &data) {
  if (data.isEmpty()) return {};
  z_stream zs{};
  if (deflateInit2(&zs, 4, Z_DEFLATED, 15 + 16, 8, Z_DEFAULT_STRATEGY) != Z_OK) return {};
  zs.next_in = reinterpret_cast<Bytef *>(const_cast<char *>(data.constData()));
  zs.avail_in = static_cast<uInt>(data.size());
  QByteArray out(static_cast<qsizetype>(deflateBound(&zs, static_cast<uLong>(data.size()))) + 32, Qt::Uninitialized);
  zs.next_out = reinterpret_cast<Bytef *>(out.data());
  zs.avail_out = static_cast<uInt>(out.size());
  const int rc = deflate(&zs, Z_FINISH);
  const auto total = static_cast<qsizetype>(zs.total_out);
  deflateEnd(&zs);
  if (rc != Z_STREAM_END) return {};
  out.resize(total);
  return out;
}

bool SyncManager::gzipDecompress(const QByteArray &data, QByteArray *out, int maxBytes) {
  if (!out) return false;
  out->clear();
  if (data.isEmpty()) return true;
  z_stream zs{};
  if (inflateInit2(&zs, 15 + 32) != Z_OK) return false;
  zs.next_in = reinterpret_cast<Bytef *>(const_cast<char *>(data.constData()));
  zs.avail_in = static_cast<uInt>(data.size());
  char chunk[16384];
  int rc = Z_OK;
  while (rc == Z_OK) {
    zs.next_out = reinterpret_cast<Bytef *>(chunk);
    zs.avail_out = sizeof(chunk);
    rc = inflate(&zs, Z_NO_FLUSH);
    const qsizetype produced = static_cast<qsizetype>(sizeof(chunk) - zs.avail_out);
    if ((rc != Z_OK && rc != Z_STREAM_END) || out->size() + produced > maxBytes) {
      inflateEnd(&zs);
      out->clear();
      return false;
    }
    out->append(chunk, produced);
  }
  inflateEnd(&zs);
  return rc == Z_STREAM_END;
}

void SyncManager::accept(qintptr descriptor) {
  if (sockets.size() >= 64) {
    QTcpSocket rejected;
    rejected.setSocketDescriptor(descriptor);
    rejected.abort();
    return;
  }
  auto socket = new QSslSocket(this);
  if (!socket->setSocketDescriptor(descriptor)) {
    socket->deleteLater();
    return;
  }
  if (!enabled() || !localPeer(socket->peerAddress(), socket->localAddress())) {
    socket->abort();
    socket->deleteLater();
    return;
  }
  sockets.insert(socket);
  socket->setSocketOption(QAbstractSocket::LowDelayOption, 1);
  socket->setSocketOption(QAbstractSocket::KeepAliveOption, 1);
  socket->setSslConfiguration(tls);
  socket->setReadBufferSize(9 * 1024 * 1024);
  // enforce a cumulative header deadline from connect so slowloris drip-feeding cannot hold a slot open
  auto timeout = new QTimer(socket);
  timeout->setObjectName("idleTimeout");
  timeout->setSingleShot(true);
  timeout->start(15000);
  connect(timeout, &QTimer::timeout, socket, [socket] { socket->abort(); });
  socket->setProperty("readingHeaders", true);
  socket->setProperty("headersParsed", false);
  socket->setProperty("headerDeadline", QDateTime::currentMSecsSinceEpoch() + 15000);
  connect(socket, &QSslSocket::disconnected, this, [this, socket] {
    sockets.remove(socket);
    blobSockets.remove(socket);
    socket->deleteLater();
  });
  connect(socket, &QSslSocket::readyRead, this, [this, socket] {
    processRequest(socket);
  });
  socket->startServerEncryption();
}
void SyncManager::processRequest(QSslSocket *socket) {
  if (!enabled() || !socket || socket->property("handled").toBool())
    return;
  auto timeout = socket->findChild<QTimer *>("idleTimeout");
  auto buffer = socket->property("request").toByteArray();
  socket->setProperty("request", QVariant());
  if (socket->bytesAvailable() > 0)
    buffer.append(socket->readAll());
  if (buffer.isEmpty())
    return;
  if (!socket->property("headersParsed").toBool()) {
    if (!socket->property("readingHeaders").toBool()) {
      socket->setProperty("readingHeaders", true);
      socket->setProperty("headerDeadline", QDateTime::currentMSecsSinceEpoch() + 15000);
      if (timeout)
        timeout->start(15000);
    } else if (QDateTime::currentMSecsSinceEpoch() > socket->property("headerDeadline").toLongLong()) {
      socket->abort();
      return;
    }
  }
  if (buffer.size() > 8 * 1024 * 1024 + 32768) {
    socket->setProperty("keepAlive", false);
    rawReply(socket, 413, "{}");
    return;
  }
  const int end = buffer.indexOf("\r\n\r\n");
  if (end < 0 || end > 32768) {
    if (buffer.size() > 32768) {
      socket->setProperty("keepAlive", false);
      rawReply(socket, 400, "{}");
      return;
    }
    socket->setProperty("request", buffer);
    return;
  }
  auto lines = buffer.left(end).split('\n');
  auto first = lines.takeFirst().trimmed().split(' ');
  if (first.size() != 3 || first[2] != "HTTP/1.1") {
    socket->setProperty("keepAlive", false);
    rawReply(socket, 400, "{}");
    return;
  }
  QMap<QString, QString> headers;
  for (auto line : lines) {
    const int colon = line.indexOf(':');
    if (colon <= 0) {
      socket->setProperty("keepAlive", false);
      rawReply(socket, 400, "{}");
      return;
    }
    auto key = QString::fromLatin1(line.left(colon)).trimmed().toLower();
    if (headers.contains(key)) {
      socket->setProperty("keepAlive", false);
      rawReply(socket, 400, "{}");
      return;
    }
    headers[key] = QString::fromLatin1(line.mid(colon + 1)).trimmed();
  }
  if (headers.contains("transfer-encoding")) {
    socket->setProperty("keepAlive", false);
    rawReply(socket, 400, "{}");
    return;
  }
  const auto encoding = headers.value("content-encoding").trimmed().toLower();
  if (!encoding.isEmpty() && encoding != "identity" && encoding != "gzip") {
    socket->setProperty("keepAlive", false);
    rawReply(socket, 415, "{\"error\":\"Unsupported content encoding\"}");
    return;
  }
  bool lengthOk = true;
  const auto length =
      headers.value("content-length", "0").toLongLong(&lengthOk);
  if (!lengthOk || length < 0 || length > 8 * 1024 * 1024) {
    socket->setProperty("keepAlive", false);
    rawReply(socket, 413, "{}");
    return;
  }
  const bool pairing = first[1] == "/sync/v1/pair" && first[0] == "POST";
  // check the peer in constant time before accepting a large upload or inflating compressed metadata
  const auto authorization = headers.value("authorization");
  QString peer;
  if (!pairing && authorization.startsWith("Bearer ") && authorization.size() > 7)
    peer = matchPeerToken(QCryptographicHash::hash(authorization.mid(7).toUtf8(), QCryptographicHash::Sha256));
  if (pairing ? (pairToken.isEmpty() || length > 4096) : peer.isEmpty()) {
    socket->setProperty("keepAlive", false);
    if (!pairing) {
      const auto now = QDateTime::currentMSecsSinceEpoch();
      if (authAttempts.size() > 64)
        authAttempts.removeIf([now](auto it) { return now - it.value().first > 120000; });
      auto &attempt = authAttempts[socket->peerAddress().toString()];
      if (now - attempt.first > 60000) attempt = {now, 0};
      if (++attempt.second > 30) {
        reply(socket, 429, {{"error", "Too many authentication attempts"}});
        return;
      }
    }
    reply(socket, 401, {{"error", pairing ? "Pairing expired or invalid" : "Device is not paired"}});
    return;
  }
  if (!peer.isEmpty()) socket->setProperty("peerId", peer);
  socket->setProperty("headersParsed", true);
  socket->setProperty("readingHeaders", false);
  socket->setProperty("headerDeadline", 0);
  const qsizetype totalSize = end + 4 + length;
  if (buffer.size() < totalSize) {
    if (timeout)
      timeout->start(pairing ? 15000 : 45000);
    socket->setProperty("request", buffer);
    return;
  }
  QByteArray body = buffer.mid(end + 4, length);
  const auto remainder = buffer.mid(totalSize);
  const int count = socket->property("keepAliveCount").toInt();
  const bool wantKeepAlive =
      headers.value("connection").toLower() != "close" && count < 4000;
  socket->setProperty("keepAlive", wantKeepAlive);
  socket->setProperty("acceptGzip",
                      headers.value("accept-encoding").contains("gzip", Qt::CaseInsensitive));
  socket->setProperty("handled", true);
  socket->setProperty("request", remainder.isEmpty() ? QVariant() : QVariant(remainder));
  if (timeout)
    timeout->stop();
  route(socket, QString::fromLatin1(first[0]), QString::fromLatin1(first[1]),
        headers, body, peer);
}
void SyncManager::finishReply(QSslSocket *socket, bool keep) {
  if (!socket || socket->state() == QAbstractSocket::UnconnectedState)
    return;
  blobSockets.remove(socket);
  if (keep && !closing) {
    socket->setProperty("keepAliveCount",
                        socket->property("keepAliveCount").toInt() + 1);
    socket->setProperty("handled", false);
    socket->setProperty("headersParsed", false);
    socket->setProperty("readingHeaders", false);
    socket->setProperty("headerDeadline", 0);
    if (auto timeout = socket->findChild<QTimer *>("idleTimeout"))
      timeout->start(45000);
    if (socket->bytesAvailable() > 0 ||
        !socket->property("request").toByteArray().isEmpty()) {
      QPointer<QSslSocket> conn(socket);
      QTimer::singleShot(0, this, [this, conn] {
        if (conn)
          processRequest(conn);
      });
    }
  } else {
    socket->disconnectFromHost();
  }
}
void SyncManager::rawReply(QSslSocket *socket, int code, const QByteArray &body,
                           const QByteArray &type, const QByteArray &headers) {
  if (!socket || socket->state() == QAbstractSocket::UnconnectedState)
    return;
  const bool keep = socket->property("keepAlive").toBool() && code != 400 &&
                    code != 413 && !closing;
  socket->setProperty("handled", true);
  QByteArray payload = body;
  QByteArray extraHeaders = headers;
  // gzip JSON metadata replies when supported so slow wifi links cut metadata payloads by ~85-90%
  if (socket->property("acceptGzip").toBool() &&
      type.startsWith("application/json") && payload.size() >= 512) {
    const QByteArray compressed = gzipCompress(payload);
    if (!compressed.isEmpty() && compressed.size() < payload.size()) {
      payload = compressed;
      extraHeaders.append("Content-Encoding: gzip\r\nVary: Accept-Encoding\r\n");
    }
  }
  const auto reason = code >= 200 && code < 300 ? "OK"
                      : code == 503             ? "Service Unavailable"
                      : code == 500             ? "Internal Server Error"
                      : code == 429             ? "Too Many Requests"
                      : code == 416             ? "Range Not Satisfiable"
                      : code == 415             ? "Unsupported Media Type"
                      : code == 413             ? "Payload Too Large"
                      : code == 401             ? "Unauthorized"
                      : code == 404             ? "Not Found"
                      : code == 409             ? "Conflict"
                                                : "Bad Request";
  const QByteArray connectionHeader =
      keep ? "Connection: keep-alive\r\nKeep-Alive: timeout=40, max=4000\r\n"
           : "Connection: close\r\n";
  const QByteArray head =
      "HTTP/1.1 " + QByteArray::number(code) + " " + reason +
      "\r\nContent-Type: " + type +
      "\r\nContent-Length: " + QByteArray::number(payload.size()) +
      "\r\nX-Sync-Caps: gzip,stream,usb\r\n" + connectionHeader + extraHeaders + "\r\n";
  if (payload.size() <= 128 * 1024) {
    socket->write(head);
    if (!payload.isEmpty()) socket->write(payload);
    finishReply(socket, keep);
    return;
  }
  auto buf = std::make_shared<QBuffer>();
  buf->setData(payload);
  buf->open(QIODevice::ReadOnly);
  pumpStream(socket, head, std::move(buf), payload.size(), keep);
}

void SyncManager::pumpStream(QSslSocket *socket, const QByteArray &head,
                             std::shared_ptr<QIODevice> source, qint64 remaining,
                             bool keep, std::function<bool(bool)> onFinish) {
  // stream in 256 KiB slices with a 1 MiB TLS pipe so wifi/usb stay saturated without blocking QML painting
  struct State {
    std::shared_ptr<QIODevice> src;
    qint64 remaining = 0;
    bool keep = false, done = false;
    QMetaObject::Connection c1, c2, c3;
  };
  auto st = std::make_shared<State>();
  st->src = std::move(source);
  st->remaining = remaining;
  st->keep = keep;
  QPointer<QSslSocket> conn(socket);
  auto finish = [this, conn, st, onFinish](bool completed) {
    if (st->done) return;
    st->done = true;
    QObject::disconnect(st->c1);
    QObject::disconnect(st->c2);
    QObject::disconnect(st->c3);
    if (st->src) st->src->close();
    const bool ok = onFinish ? onFinish(completed) : completed;
    if (conn) {
      blobSockets.remove(conn.data());
      if (ok) finishReply(conn, st->keep);
      else if (conn->state() == QAbstractSocket::ConnectedState) conn->abort();
    }
  };
  auto pump = [this, conn, st, finish]() {
    if (st->done) return;
    if (!conn || conn->state() != QAbstractSocket::ConnectedState || closing) { finish(false); return; }
    if (auto *t = conn->findChild<QTimer *>("idleTimeout")) t->start(60000);
    while (st->remaining > 0 && (conn->bytesToWrite() + conn->encryptedBytesToWrite()) < 1024 * 1024) {
      const QByteArray chunk = st->src->read(qMin<qint64>(256 * 1024, st->remaining));
      if (chunk.isEmpty() || conn->write(chunk) != chunk.size()) { finish(false); return; }
      st->remaining -= chunk.size();
    }
    if (st->remaining <= 0) finish(true);
  };
  st->c1 = connect(socket, &QIODevice::bytesWritten, this, [pump](qint64) { pump(); });
  st->c2 = connect(socket, &QSslSocket::encryptedBytesWritten, this, [pump](qint64) { pump(); });
  st->c3 = connect(socket, &QSslSocket::disconnected, this, [finish] { finish(false); });
  socket->write(head);
  pump();
}

void SyncManager::streamFileReply(QSslSocket *socket, const QString &path,
                                  qint64 offset, qint64 totalSize,
                                  qint64 expectedMtime) {
  if (!socket || socket->state() != QAbstractSocket::ConnectedState || closing) return;
  auto file = std::make_shared<QFile>(path);
  if (!file->open(QIODevice::ReadOnly) || !file->seek(offset)) { reply(socket, 404, {{"error", "Cannot open content"}}); return; }
  const qint64 remaining = totalSize - offset;
  if (remaining <= 0) { reply(socket, 416, {{"error", "Range exceeds file"}, {"size", totalSize}}); return; }
  const bool keep = socket->property("keepAlive").toBool() && !closing;
  socket->setProperty("handled", true);
  blobSockets.insert(socket);
  ++activeBlobReads;
  noteTransferActivity({}, offset == 0);
  const QByteArray head =
      "HTTP/1.1 206 Partial Content\r\nContent-Type: application/octet-stream\r\nContent-Length: " +
      QByteArray::number(remaining) + "\r\nContent-Range: bytes " + QByteArray::number(offset) + "-" +
      QByteArray::number(totalSize - 1) + "/" + QByteArray::number(totalSize) +
      "\r\nX-Sync-Caps: gzip,stream,usb\r\n" +
      (keep ? "Connection: keep-alive\r\nKeep-Alive: timeout=40, max=4000\r\n\r\n" : "Connection: close\r\n\r\n");
  pumpStream(socket, head, std::move(file), remaining, keep, [this, path, totalSize, expectedMtime](bool completed) {
    --activeBlobReads;
    if (!completed) return false;
    const QFileInfo after(path);
    return after.size() == totalSize && after.lastModified().toMSecsSinceEpoch() == expectedMtime;
  });
}
void SyncManager::reply(QSslSocket *socket, int status,
                        const QVariantMap &value) {
  rawReply(socket, status, json(value));
}
void SyncManager::route(QSslSocket *socket, const QString &method,
                        const QString &target,
                        const QMap<QString, QString> &headers,
                        QByteArray body, const QString &peer) {
  const QUrl url("https://localhost" + target);
  const auto path = url.path();
  if (peer.isEmpty()) {
    const auto now = QDateTime::currentMSecsSinceEpoch();
    if (pairingAttempts.size() > 64)
      pairingAttempts.removeIf([now](auto it) { return now - it.value().first > 120000; });
    auto &attempt = pairingAttempts[socket->peerAddress().toString()];
    if (now - attempt.first > 60000)
      attempt = {now, 0};
    if (++attempt.second > 10) {
      reply(socket, 429, {{"error", "Too many pairing attempts"}});
      return;
    }
    auto request = decode(body).toMap();
    const auto token = request["token"].toString().toUtf8(),
               expected = pairToken.toUtf8();
    if (expected.isEmpty() || pairUntil < now ||
        token.size() != expected.size() ||
        CRYPTO_memcmp(token.constData(), expected.constData(),
                      expected.size()) != 0) {
      reply(socket, 401, {{"error", "Pairing expired or invalid"}});
      return;
    }
    auto id = request["deviceId"].toString();
    if (QUuid(id).isNull()) {
      reply(socket, 400, {{"error", "Invalid device identity"}});
      return;
    }
    id = QUuid(id).toString(QUuid::WithoutBraces);
    const auto deviceKey = request["deviceKey"].toString();
    if (!deviceKey.isEmpty() && !validHash(deviceKey)) {
      reply(socket, 400, {{"error", "Invalid device key"}}); return;
    }
    QSet<QString> replaced;
    if (!pairReplacement.isEmpty()) replaced.insert(pairReplacement);
    if (!deviceKey.isEmpty())
      for (auto value : s->rows("SELECT peer FROM sync_device_keys WHERE key=?", {deviceKey}))
        replaced.insert(value.toMap()["peer"].toString());
    auto previous = request["previousCredential"].toString();
    if (!previous.isEmpty())
      for (auto value : s->rows("SELECT id FROM sync_peers WHERE token=?", {hashToken(previous)}))
        replaced.insert(value.toMap()["id"].toString());
    for (auto value : s->rows("SELECT id FROM sync_peers")) {
      const auto old = value.toMap()["id"].toString();
      if (QUuid(old) == QUuid(id)) replaced.insert(old);
    }
    if (!s->db().transaction()) { reply(socket, 500, {{"error", "Cannot update pairing"}}); return; }
    bool ok = true;
    for (const auto &old : replaced) if (old != id) {
      ok = s->exec("DELETE FROM sync_device_keys WHERE peer=?", {old}) && ok;
      ok = s->exec("DELETE FROM sync_peers WHERE id=?", {old}) && ok;
      ok = s->exec("DELETE FROM sync_conflicts WHERE peer=?", {old}) && ok;
    }
    auto credential = randomToken();
    ok = s->exec(
        "INSERT INTO sync_peers(id,name,token,lastSeen,ack) VALUES(?,?,?,?,0) "
        "ON CONFLICT(id) DO UPDATE SET "
        "name=excluded.name,token=excluded.token,lastSeen=excluded.lastSeen",
        {id, request["name"].toString().left(200), hashToken(credential), now}) && ok;
    if (!deviceKey.isEmpty()) {
      ok = s->exec("DELETE FROM sync_device_keys WHERE peer=?", {id}) && ok;
      ok = s->exec("INSERT INTO sync_device_keys(key,peer) VALUES(?,?) ON CONFLICT(key) DO UPDATE SET peer=excluded.peer", {deviceKey,id}) && ok;
    }
    if (!ok || !s->db().commit()) {
      s->db().rollback(); reply(socket, 500, {{"error", "Cannot save pairing"}}); return;
    }
    pairReplacement.clear();
    pairToken.clear();
    pairUntil = 0;
    link.clear();
    qr.clear();
    // populate pairedKeys before replying so an immediate keep-alive request never hits 401
    refreshPairedKeys();
    reply(socket, 200,
          {{"deviceId", s->setting("libraryIdentity")},
           {"name", QHostInfo::localHostName()},
           {"credential", credential},
           {"protocol", 1}});
    emit pairingChanged();
    emit devicesChanged();
    emit conflictsChanged();
    emit changed();
    return;
  }
  if (headers.value("content-encoding").toLower() == "gzip" && !body.isEmpty()) {
    QByteArray inflated;
    if (!gzipDecompress(body, &inflated, 16 * 1024 * 1024)) {
      socket->setProperty("keepAlive", false);
      rawReply(socket, 400, "{\"error\":\"Invalid gzip request body\"}");
      return;
    }
    body = std::move(inflated);
  }
  touchPeerLastSeen(peer);
  if (maintenance() && (method == "POST" || method == "PUT")) {
    reply(socket, 503, {{"error", "Library maintenance is in progress"}, {"retry", true}}); return;
  }
  if (path == "/sync/v1/ping" && method == "GET") {
    reply(socket, 200,
          {{"ok", true},
           {"port", int(server.serverPort())},
           {"caps", QVariantList{"gzip", "stream", "usb"}}});
    return;
  }
  if (path == "/sync/v1/catalog" && method == "GET") {
    reply(socket, 200, catalog());
    return;
  }
  if (path == "/sync/v1/scoped-pull" && method == "POST") {
    const auto req = QJsonDocument::fromJson(body);
    if (!req.isObject()) {
      reply(socket, 400, {{"error", "Expected a scoped sync request object"}});
      return;
    }
    const auto obj = req.object();
    QStringList trackIds, collectionIds;
    for (const auto &v : obj.value("trackIds").toArray()) {
      if (trackIds.size() >= 50000) break;
      const auto id = v.toString();
      if (!id.isEmpty()) trackIds << id;
    }
    for (const auto &v : obj.value("collectionIds").toArray()) {
      if (collectionIds.size() >= 10000) break;
      const auto id = v.toString();
      if (!id.isEmpty()) collectionIds << id;
    }
    const bool includeLikes = obj.value("includeLikes").toBool(true);
    handleScopedPull(socket, trackIds, collectionIds, includeLikes);
    return;
  }
  if (path == "/sync/v1/changes" && method == "GET") {
    if (preparing || scopedPreparing || hasNonCounterDirty()) {
      prepare();
      reply(socket, 503,
            {{"error", "Preparing desktop library"}, {"retry", true}});
      return;
    }
    noteTransferActivity("Syncing library changes…", false);
    QUrlQuery query(url);
    reply(socket, 200, changes(query.queryItemValue("cursor").toLongLong()));
    return;
  }
  if (path == "/sync/v1/changes" && method == "POST") {
    const auto request = QJsonDocument::fromJson(body);
    if (!request.isObject() || !request.object().value("operations").isArray()) {
      reply(socket, 400, {{"error", "Expected a sync operations array"}}); return;
    }
    const bool scoped = request.object().value("scoped").toBool(false);
    exchangeAsync(socket, peer, request.object().value("operations").toArray().toVariantList(), scoped);
    return;
  }
  if (path == "/sync/v1/ack" && method == "POST") {
    const qint64 cursor = decode(body).toMap().value("cursor", 0).toLongLong();
    if (cursor > 0)
      s->exec("UPDATE sync_peers SET ack=MAX(ack,?) WHERE id=?", {cursor, peer});
    // avoid clearing another paired phone's active transfer indicator on a poll ack
    if (activeUploads.isEmpty() && activeBlobReads == 0 && activeBlobWrites == 0)
      finishTransferActivity();
    reply(socket, 200, {{"ok", true}});
    return;
  }
  if (path == "/sync/v1/review" && method == "POST") {
    if (preparing || scopedPreparing || hasNonCounterDirty()) {
      prepare(); reply(socket,503,{{"error","Preparing desktop library"},{"retry",true}}); return;
    }
    const auto request=decode(body).toMap();
    const auto key=canonicalKey(peer,"tracks",request["key"].toString());
    const auto current=s->rows("SELECT revision,payload FROM sync_entities WHERE entity='tracks' AND key=?",{key}).value(0).toMap();
    if (key.isEmpty() || key.size()>200 || current.isEmpty()) {reply(socket,400,{{"error","Song is not in the shared library"}});return;}
    auto phone=request.value("phone");
    if (phone.isValid() && !phone.isNull()) { auto fields=rewrite(peer,"tracks",phone.toMap());fields["id"]=key;phone=fields; }
    const auto desktop=decode(current["payload"].toByteArray());
    QStringList changedFields;
    if (phone.isNull() || !phone.isValid() || desktop.isNull() || !desktop.isValid()) changedFields<<"deletion";
    else {
      const auto left=desktop.toMap(),right=phone.toMap();
      for (const auto &field : {"title","artist","album","albumArtist","genre","year","number","disc","duration","speed","nightcore","volumePercent","sourceUrl","uploader","videoTitle","videoId","sourceProvider","sourceItemId","audioHash","artHash"}) {
        if ((QString(field) == "disc" || QString(field) == "videoId") && !right.contains(field))
          continue;
        if (!syncValuesEqual(left.value(field), right.value(field))) changedFields<<field;
      }
    }
    if (changedFields.isEmpty()) {reply(socket,200,{{"unchanged",true}});return;}
    auto id=s->rows("SELECT id FROM sync_conflicts WHERE peer=? AND entity='tracks' AND key=? LIMIT 1",{peer,key}).value(0).toMap()["id"].toString();
    if (id.isEmpty()) id=uuid();
    if (!s->exec("INSERT INTO sync_conflicts VALUES(?,?,?,'tracks',?,?,?,?,?) ON CONFLICT(id) DO UPDATE SET local=excluded.local,remote=excluded.remote,revision=excluded.revision,fields=excluded.fields",
         {id,peer,QString("review"),key,QString::fromUtf8(json(desktop)),QString::fromUtf8(json(phone)),current["revision"],QString::fromUtf8(json(changedFields))})) {
      reply(socket,500,{{"error","Could not save the review"}});return;
    }
    reply(socket,200,{{"conflict",id},{"revision",current["revision"]},{"desktop",desktop}});emit conflictsChanged();emit changed();return;
  }
  if (path == "/sync/v1/conflicts" && method == "GET") {
    reply(socket, 200,
          {{"conflicts",
            s->rows("SELECT id,entity,key,local,remote,revision,fields FROM "
                    "sync_conflicts WHERE peer=?",
                    {peer})}});
    return;
  }
  if ((path == "/sync/v1/resolve" || path == "/sync/v1/resolve-batch") && method == "POST") {
    if (maintenance() || preparing || scopedPreparing || exchanging || resolving) {
      reply(socket, 503, {{"error", "Another library operation is in progress"}, {"retry", true}}); return;
    }
    if (hasNonCounterDirty()) {
      prepare(); reply(socket, 503, {{"error", "Preparing desktop library"}, {"retry", true}}); return;
    }
    const auto r = decode(body).toMap();
    if (path.endsWith("resolve-batch")) {
      const auto choices = r["choices"].toList();
      if (choices.isEmpty() || choices.size() > 100) {
        reply(socket, 400, {{"error", "Choose between 1 and 100 song choices per request"}}); return;
      }
      startResolutions(choices, r["usePhone"].toBool(), peer, socket); return;
    }
    const auto id = r["id"].toString();
    if (s->rows("SELECT id FROM sync_conflicts WHERE id=? AND peer=?", {id, peer}).isEmpty()) {
      reply(socket, 404, {{"error", "Conflict no longer exists"}}); return;
    }
    emit aboutToApply();
    auto result = resolveConflict(id, r["usePhone"].toBool(), r.value("revision", -1).toLongLong(), r["phoneVersion"].toString(), peer);
    result["ok"] = result["status"] == "resolved";
    if (result["status"] == "resolved") emit applied();
    emit conflictsChanged();
    emitStatus(true);
    reply(socket, 200, result); return;
  }
  if (path == "/sync/v1/presets") {
    auto currentEqState = [&]() -> QVariantMap {
      return {
          {"enabled", s->setting("eqEnabled", false).toBool()},
          {"preset", s->setting("eqPreset", "Flat").toString()},
          {"gains", s->setting("eqGains", QVariantList{0, 0, 0, 0, 0, 0, 0, 0, 0, 0}).toList()},
          {"updatedAt", s->setting("eqStateUpdatedAt", 0).toLongLong()},
      };
    };
    auto currentShuffleBlacklist = [&]() -> QVariantMap {
      return {
          {"tracks", s->setting("excludedShuffleTracks", QStringList{}).toStringList()},
          {"artists", s->setting("excludedShuffleArtists", QStringList{}).toStringList()},
          {"updatedAt", qMax<qint64>(0, s->setting("shuffleBlacklistUpdatedAt", 0).toLongLong())},
      };
    };
    if (method == "GET") {
      QVariantMap resp{
          {"eqPresets", s->setting("eqCustomPresets", QVariantList{}).toList()},
          {"eqState", currentEqState()},
          {"shuffleBlacklist", currentShuffleBlacklist()},
      };
      reply(socket, 200, resp);
      return;
    }
    if (method == "POST") {
      const auto req = decode(body).toMap();
      const auto incoming = req.value("eqPresets").toList();
      const auto local = s->setting("eqCustomPresets", QVariantList{}).toList();
      const auto merged = mergeEqPresets(local, incoming);
      const auto localState = currentEqState();
      const auto incomingState = req.value("eqState").toMap();
      const auto mergedState = mergeEqState(localState, incomingState, merged);
      bool changedAny = false;
      if (merged != local) {
        s->setSetting("eqCustomPresets", merged);
        changedAny = true;
      }
      if (mergedState != localState) {
        s->setSetting("eqEnabled", mergedState.value("enabled").toBool());
        s->setSetting("eqPreset", mergedState.value("preset").toString());
        s->setSetting("eqGains", mergedState.value("gains").toList());
        s->setSetting("eqStateUpdatedAt", mergedState.value("updatedAt").toLongLong());
        changedAny = true;
      }
      if (changedAny) emit presetsChanged();
      QVariantMap resp{{"eqPresets", merged}, {"eqState", mergedState}};
      // honor the phone's Music to Sync choice: merge blacklists whenever the phone includes them
      if (req.contains("shuffleBlacklist") &&
          req.value("shuffleBlacklist").typeId() == QMetaType::QVariantMap) {
        const auto localBl = currentShuffleBlacklist();
        auto incomingBl = req.value("shuffleBlacklist").toMap();
        // map any aliased phone track ids to desktop canonical ids before merging
        QStringList mappedTracks;
        const auto rawTracks = incomingBl.value("tracks").toList();
        mappedTracks.reserve(rawTracks.size());
        for (const auto &v : rawTracks) {
          const QString id = v.toString().trimmed();
          if (!id.isEmpty()) mappedTracks << canonicalKey(peer, "tracks", id);
        }
        incomingBl["tracks"] = mappedTracks;
        const auto mergedBl = mergeShuffleBlacklist(localBl, incomingBl);
        const auto normLocalBl = mergeShuffleBlacklist(localBl, {});
        if (mergedBl != normLocalBl) {
          s->setSetting("excludedShuffleTracks", mergedBl.value("tracks").toStringList());
          s->setSetting("excludedShuffleArtists", mergedBl.value("artists").toStringList());
          s->setSetting("shuffleBlacklistUpdatedAt", mergedBl.value("updatedAt").toLongLong());
          emit shuffleBlacklistChanged();
        }
        resp["shuffleBlacklist"] = mergedBl;
      }
      reply(socket, 200, resp);
      return;
    }
  }
  if (path == "/sync/v1/blobs/check" && method == "POST") {
    const auto r = decode(body).toMap();
    const auto hashes = r["hashes"].toList();
    if (hashes.size() > 5000) {
      reply(socket, 400, {{"error", "Too many hashes in one check"}});
      return;
    }
    struct BlobCheckItem {
      QString hash;
      QString path;
      qint64 size = -1;
      qint64 mtime = -1;
      bool found = false;
    };
    QVector<BlobCheckItem> checks;
    checks.reserve(hashes.size());
    QSqlQuery q(s->db());
    q.prepare("SELECT path,size,mtime FROM sync_blobs WHERE hash=?");
    for (const auto &value : hashes) {
      const auto hash = value.toString();
      if (!validHash(hash))
        continue;
      BlobCheckItem item{hash, {}, -1, -1, false};
      q.bindValue(0, hash);
      if (q.exec() && q.next()) {
        item.path = q.value(0).toString();
        item.size = q.value(1).toLongLong();
        item.mtime = q.value(2).toLongLong();
        item.found = true;
      }
      checks.append(std::move(item));
    }
    // stat up to 5000 blob files off the UI thread
    noteTransferActivity("Checking synced media…", false);
    QPointer<QSslSocket> sock(socket);
    auto *watcher = new QFutureWatcher<QVariantList>(this);
    connect(watcher, &QFutureWatcher<QVariantList>::finished, this, [this, watcher, sock] {
      const auto missing = watcher->result();
      watcher->deleteLater();
      if (closing || !sock || sock->state() != QAbstractSocket::ConnectedState) return;
      reply(sock, 200, {{"missing", missing}});
    });
    watcher->setFuture(QtConcurrent::run(&syncPool, [checks = std::move(checks)] {
      QVariantList missing;
      for (const auto &item : checks) {
        bool ok = false;
        if (item.found) {
          QFileInfo fi(item.path);
          ok = fi.isFile() && fi.size() == item.size &&
               fi.lastModified().toMSecsSinceEpoch() == item.mtime;
        }
        if (!ok) missing << item.hash;
      }
      return missing;
    }));
    return;
  }
  if (path.startsWith("/sync/v1/blobs/")) {
    const auto hash = path.section('/', -1);
    if (!validHash(hash)) {
      reply(socket, 400, {{"error", "Invalid hash"}});
      return;
    }
    if (method == "GET" || method == "HEAD") {
      const auto blob = s->rows("SELECT * FROM sync_blobs WHERE hash=?", {hash})
                            .value(0)
                            .toMap();
      QFileInfo fi(blob["path"].toString());
      if (!fi.isFile()) {
        reply(socket, 404, {{"error", "Content unavailable"}});
        return;
      }
      if (fi.size() != blob["size"].toLongLong() ||
          fi.lastModified().toMSecsSinceEpoch() != blob["mtime"].toLongLong()) {
        reply(socket, 409, {{"error", "File changed; sync again"}});
        return;
      }
      if (method == "HEAD") {
        rawReply(socket, 200, {}, "application/octet-stream",
                 "X-Content-Size: " + QByteArray::number(fi.size()) + "\r\n");
        return;
      }
      auto range = headers.value("range");
      qint64 offset = 0;
      if (!range.isEmpty()) {
        const auto match = QRegularExpression("^bytes=(\\d+)-\\z").match(range);
        if (!match.hasMatch()) {
          reply(socket, 400, {{"error", "Invalid range"}});
          return;
        }
        bool rangeOk = false;
        offset = match.captured(1).toLongLong(&rangeOk);
        if (!rangeOk || offset < 0) {
          reply(socket, 400, {{"error", "Invalid range"}});
          return;
        }
      }
      if (offset >= fi.size()) {
        reply(socket, 416, {{"error", "Range exceeds file"}, {"size", fi.size()}});
        return;
      }
      if (activeBlobReads >= 8 || blobSockets.size() >= 8) {
        reply(socket, 503, {{"error", "Desktop transfers are busy"}, {"retry", true}});
        return;
      }
      if (headers.value("x-stream-blob") == "1") {
        streamFileReply(socket, fi.filePath(), offset, fi.size(),
                        blob["mtime"].toLongLong());
        return;
      }
      // legacy clients without X-Stream-Blob keep 2 MiB range replies for backwards compatibility
      blobSockets.insert(socket);
      ++activeBlobReads;
      noteTransferActivity({}, offset == 0);
      auto watcher = new QFutureWatcher<QVariantMap>(this);
      QPointer<QSslSocket> connection(socket);
      connect(watcher, &QFutureWatcher<QVariantMap>::finished, this,
              [this, watcher, connection, offset, total = fi.size()] {
        --activeBlobReads;
        const auto result = watcher->result();
        watcher->deleteLater();
        if (!connection) return;
        if (result.contains("error")) {
          reply(connection, result.value("status", 404).toInt(), result); return;
        }
        const auto data = result["data"].toByteArray();
        rawReply(connection, 206, data, "application/octet-stream",
                 "Content-Range: bytes " + QByteArray::number(offset) + "-" +
                 QByteArray::number(offset + data.size() - 1) + "/" +
                 QByteArray::number(total) + "\r\n");
      });
      watcher->setFuture(QtConcurrent::run(&syncPool, [fi, offset] {
        QFile file(fi.filePath());
        if (!file.open(QIODevice::ReadOnly) || !file.seek(offset))
          return QVariantMap{{"error", "Cannot open content"}, {"status", 404}};
        // read 2 MiB ranges so peak buffer memory and UI-thread TLS streaming stay lightweight
        const auto count = qMin(qint64(2 * 1024 * 1024), fi.size() - offset);
        const auto data = file.read(count);
        const QFileInfo after(fi.filePath());
        if (data.size() != count || after.size() != fi.size() || after.lastModified() != fi.lastModified())
          return QVariantMap{{"error", "File changed; sync again"}, {"status", 409}};
        return QVariantMap{{"data", data}};
      }));
      return;
    }
    if (method == "PUT") {
      bool offsetOk = false;
      const auto offset = headers.value("x-offset", "0").toLongLong(&offsetOk);
      constexpr qint64 kMaxBlobBytes = 2LL * 1024 * 1024 * 1024;
      if (!offsetOk || offset < 0 || offset > kMaxBlobBytes || body.size() > kMaxBlobBytes - offset) {
        reply(socket, offset < 0 || !offsetOk ? 400 : 413, {{"error", "Invalid upload offset or size"}});
        return;
      }
      const bool complete = headers.value("x-complete") == "1";
      const bool reset = offset == 0 && headers.value("x-reset") == "1";
      const QString uploadKey = peer + ":" + hash;
      if (activeUploads.contains(uploadKey) || activePublishHashes.contains(hash) || activeBlobWrites >= 8) {
        reply(socket, 503, {{"error", "Desktop upload is busy"}, {"retry", true}});
        return;
      }
      // reject unreferenced blob hashes before staging chunks to disk so incomplete uploads cannot exhaust storage
      const bool referenced = !s->rows(
          "SELECT 1 FROM ("
          "SELECT 1 FROM sync_entities WHERE entity='tracks' AND payload<>'null' AND json_extract(payload,'$.audioHash')=? "
          "UNION ALL "
          "SELECT 1 FROM sync_entities WHERE payload<>'null' AND json_extract(payload,'$.artHash')=?"
          ") LIMIT 1",
          {hash, hash}).isEmpty();
      if (!referenced) {
        reply(socket, 400, {{"error", "Content is not referenced by the shared library"}});
        return;
      }
      activeUploads.insert(uploadKey);
      ++activeBlobWrites;
      noteTransferActivity({}, false);
      const auto stagePath = stateDir + "/incoming/" + peer + "-" + hash + ".part";
      auto watcher = new QFutureWatcher<QVariantMap>(this);
      QPointer<QSslSocket> connection(socket);
      connect(watcher, &QFutureWatcher<QVariantMap>::finished, this,
              [this, watcher, connection, uploadKey, hash, stagePath, complete] {
        --activeBlobWrites;
        const auto result = watcher->result();
        watcher->deleteLater();
        if (closing) {
          activeUploads.remove(uploadKey);
          return;
        }
        if (result.contains("error") || result.contains("conflict")) {
          activeUploads.remove(uploadKey);
          if (!connection) return;
          if (result.contains("conflict"))
            reply(connection, 409, {{"offset", result["offset"]}});
          else
            reply(connection, 400, {{"error", result["error"]}});
          return;
        }
        if (complete) {
          if (!connection) {
            activeUploads.remove(uploadKey);
            return;
          }
          finishUpload(connection, uploadKey, hash, stagePath);
        } else {
          activeUploads.remove(uploadKey);
          if (connection) reply(connection, 200, {{"offset", result["offset"]}});
        }
      });
      watcher->setFuture(QtConcurrent::run(&syncPool, [stagePath, offset, reset, body] {
        QFile file(stagePath);
        if (!file.open(QIODevice::ReadWrite))
          return QVariantMap{{"error", "Cannot stage incoming content"}};
        if (reset) {
          if (!file.resize(0))
            return QVariantMap{{"error", "Cannot reset incoming content"}};
        } else if (offset != file.size())
          return QVariantMap{{"conflict", true}, {"offset", file.size()}};
        if (!file.seek(offset) || file.write(body) != body.size())
          return QVariantMap{{"error", "Could not write content; check disk space"}};
        file.close();
        return QVariantMap{{"offset", offset + body.size()}};
      }));
      return;
    }
  }
  reply(socket, 404, {{"error", "Unknown endpoint"}});
}
void SyncManager::finishUpload(QSslSocket *socket, const QString &uploadKey,
                               const QString &hash, const QString &file) {
  // query both indexed partial paths instead of scanning the entire sync_entities table
  auto reference =
      s->rows("SELECT entity,key,payload FROM ("
              "SELECT entity,key,payload FROM sync_entities WHERE entity='tracks' AND payload<>'null' AND json_extract(payload,'$.audioHash')=? "
              "UNION ALL "
              "SELECT entity,key,payload FROM sync_entities WHERE payload<>'null' AND json_extract(payload,'$.artHash')=?"
              ") LIMIT 1",
              {hash, hash})
          .value(0)
          .toMap();
  if (reference.isEmpty()) {
    activeUploads.remove(uploadKey);
    QFile::remove(file);
    reply(socket, 400,
          {{"error", "Content is not referenced by the shared library"}});
    return;
  }
  if (activePublishHashes.contains(hash)) {
    activeUploads.remove(uploadKey);
    reply(socket, 503, {{"error", "Desktop upload is busy"}, {"retry", true}});
    return;
  }
  activePublishHashes.insert(hash);
  const auto payload = decode(reference["payload"].toByteArray()).toMap();
  const bool audio = payload["audioHash"] == hash;
  QString target;
  bool overwritingExisting = false;
  if (audio) {
    auto extension =
        QFileInfo(payload["fileName"].toString()).suffix().toLower();
    if (!QRegularExpression("^[a-z0-9]{1,10}\\z").match(extension).hasMatch())
      extension = "mp3";
    const auto currentRow =
        s->rows("SELECT t.id,t.path,t.size,t.mtime FROM tracks t JOIN sync_entities e ON e.entity='tracks' AND e.key=t.id "
                "WHERE e.payload<>'null' AND json_extract(e.payload,'$.audioHash')=? "
                "AND t.deleted=0 AND t.mergedInto='' LIMIT 1",
                {hash})
            .value(0)
            .toMap();
    const QString current = currentRow["path"].toString();
    const QString currentTrackId = currentRow["id"].toString();
    const QFileInfo currentInfo(current);
    const bool currentDirty = !currentTrackId.isEmpty() &&
        !s->rows("SELECT 1 FROM sync_dirty WHERE entity='tracks' AND key=? LIMIT 1", {currentTrackId}).isEmpty();
    const auto prevBlob = s->rows("SELECT size,mtime FROM sync_blobs WHERE hash=? AND path=? LIMIT 1",
                                  {hash, current}).value(0).toMap();
    const bool diskUnchanged = !prevBlob.isEmpty() &&
        currentInfo.size() == prevBlob["size"].toLongLong() &&
        currentInfo.lastModified().toMSecsSinceEpoch() == prevBlob["mtime"].toLongLong();
    // only reuse the existing path when it is not locally dirty or replaced on disk
    if (currentInfo.isFile() && currentInfo.suffix().toLower() == extension && !currentDirty && diskUnchanged) {
      target = current;
      overwritingExisting = true;
    } else {
      auto dir = s->setting("musicDir", QDir::homePath() + "/Music/SillyPlayer")
                     .toString() +
                 "/Synced";
      QDir().mkpath(dir);
      target = dir + "/" + hash + "." + extension;
      overwritingExisting = QFileInfo::exists(target);
    }
  } else {
    QDir().mkpath(stateDir + "/art");
    target = stateDir + "/art/" + hash + ".img";
  }
  const bool useWriteHooks = audio && overwritingExisting;
  const QVariantMap writeToken =
      (useWriteHooks && beforeFileWrite) ? beforeFileWrite({target}) : QVariantMap{};
  auto watcher = new QFutureWatcher<QVariantMap>(this);
  QPointer<QSslSocket> connection(socket);
  connect(
      watcher, &QFutureWatcher<QVariantMap>::finished, this,
      [this, watcher, connection, uploadKey, hash, target, audio, useWriteHooks, writeToken] {
        activeUploads.remove(uploadKey);
        activePublishHashes.remove(hash);
        auto result = watcher->result();
        watcher->deleteLater();
        if (closing) {
          if (useWriteHooks && afterFileWrite) afterFileWrite(writeToken);
          return;
        }
        if (result.contains("error")) {
          if (useWriteHooks && afterFileWrite) afterFileWrite(writeToken);
          if (connection)
            reply(connection, 400, result);
          return;
        }
        const qint64 size = result["size"].toLongLong();
        const qint64 mtime = result["mtime"].toLongLong();
        const QString fileId = result["identity"].toString();
        if (!s->db().transaction()) {
          if (useWriteHooks && afterFileWrite) afterFileWrite(writeToken);
          if (connection)
            reply(connection, 500, {{"error", "Could not start database transaction"}});
          return;
        }
        bool ok = true;
        QString dbErr;
        auto checkExec = [&](const QString &sql, const QVariantList &args = {}) {
          if (!ok) return false;
          if (!s->exec(sql, args)) {
            ok = false;
            dbErr = s->error();
          }
          return ok;
        };
        checkExec("INSERT INTO sync_blobs VALUES(?,?,?,?,?) ON CONFLICT(hash) DO "
                  "UPDATE SET "
                  "path=excluded.path,size=excluded.size,mtime=excluded.mtime",
                  {hash, target, size, mtime, audio ? "audio" : "art"});
        checkExec("UPDATE sync_control SET applying=1 WHERE id=1");
        const auto rows =
            s->rows("SELECT entity,key,payload FROM sync_entities WHERE entity='tracks' AND payload<>'null' AND json_extract(payload,'$.audioHash')=? "
                    "UNION "
                    "SELECT entity,key,payload FROM sync_entities WHERE payload<>'null' AND json_extract(payload,'$.artHash')=?",
                    {hash, hash});
        QString why;
        const QString artUrl = QUrl::fromLocalFile(target).toString();
        for (const auto &v : rows) {
          if (!ok) break;
          const auto r = v.toMap();
          const QString entity = r["entity"].toString();
          const QString key = r["key"].toString();
          const auto p = decode(r["payload"].toByteArray()).toMap();
          const bool isDirty = !s->rows("SELECT 1 FROM sync_dirty WHERE entity=? AND key=? LIMIT 1",
                                        {entity, key}).isEmpty();
          if (entity == "tracks") {
            const auto existing =
                s->rows("SELECT path,deleted,mergedInto,art FROM tracks WHERE id=?", {key})
                    .value(0)
                    .toMap();
            if (existing.isEmpty()) {
              // only insert via apply when the track does not exist locally yet and has no dirty entry
              if (!isDirty && ((audio && p["audioHash"].toString() == hash) ||
                               (!audio && p["artHash"].toString() == hash))) {
                if (!apply(entity, key, p, &why)) {
                  ok = false;
                  dbErr = why;
                  break;
                }
                if (audio && p["audioHash"].toString() == hash) {
                  checkExec("UPDATE tracks SET path=?,size=?,mtime=?,identity=?,available=1,managed=1 "
                            "WHERE id=? AND deleted=0 AND mergedInto=''",
                            {target, size, mtime, fileId, key});
                }
              }
              continue;
            }
            const bool live = !existing["deleted"].toBool() &&
                              existing["mergedInto"].toString().isEmpty();
            if (!live) continue;
            if (audio && p["audioHash"].toString() == hash) {
              const QString existingPath = existing["path"].toString();
              const bool missingPath = existingPath.isEmpty() || existingPath.startsWith("sync://") ||
                                       !QFileInfo::exists(existingPath);
              if (!isDirty || missingPath) {
                checkExec("UPDATE tracks SET path=?,size=?,mtime=?,identity=?,available=1,managed=1 "
                          "WHERE id=? AND deleted=0 AND mergedInto=''",
                          {target, size, mtime, fileId, key});
              }
            }
            if (!audio && p["artHash"].toString() == hash) {
              const QString currentArt = existing["art"].toString();
              const bool artMissing = currentArt.isEmpty() || !QFileInfo::exists(filePath(currentArt));
              if (!isDirty || artMissing) {
                checkExec("UPDATE tracks SET art=? WHERE id=? AND deleted=0 AND mergedInto=''",
                          {artUrl, key});
              }
            }
          } else if (entity == "collections" && !audio && p["artHash"].toString() == hash) {
            const auto existing =
                s->rows("SELECT art FROM collections WHERE id=?", {key})
                    .value(0)
                    .toMap();
            if (existing.isEmpty()) {
              if (!isDirty && !apply(entity, key, p, &why)) {
                ok = false;
                dbErr = why;
                break;
              }
            } else {
              const QString currentArt = existing["art"].toString();
              const bool artMissing = currentArt.isEmpty() || !QFileInfo::exists(filePath(currentArt));
              if (!isDirty || artMissing) {
                checkExec("UPDATE collections SET art=? WHERE id=?", {artUrl, key});
              }
            }
          }
        }
        checkExec("UPDATE sync_control SET applying=0 WHERE id=1");
        if (ok && !s->db().commit()) {
          ok = false;
          dbErr = s->db().lastError().text();
        }
        if (!ok) {
          s->db().rollback();
          if (useWriteHooks && afterFileWrite) afterFileWrite(writeToken);
          if (connection)
            reply(connection, 500, {{"error", dbErr.isEmpty() ? QStringLiteral("Could not record uploaded content") : dbErr}});
          return;
        }
        if (useWriteHooks && afterFileWrite) afterFileWrite(writeToken);
        if (connection)
          reply(connection, 200,
                {{"complete", true}, {"hash", hash}, {"offset", size}});
        // coalesce UI library refreshes across multi-file transfers instead of rebuilding models per file
        noteTransferActivity({}, true);
        scheduleApplied();
      });
  watcher->setFuture(QtConcurrent::run(&syncPool, [file, target, hash, useWriteHooks] {
    try {
      if (hashFile(file) != hash) {
        QFile::remove(file);
        throw std::runtime_error(
            "Content checksum mismatch; retry the transfer");
      }
      if (useWriteHooks) {
        const QFileInfo targetInfo(target);
        const QString tempPath =
            targetInfo.absolutePath() + "/.sillyplayer-sync-" + uuid() +
            (targetInfo.suffix().isEmpty() ? QString() : "." + targetInfo.suffix());
        auto cleanup = qScopeGuard([tempPath] { QFile::remove(tempPath); });
        QFile input(file);
        QFile output(tempPath);
        if (!input.open(QIODevice::ReadOnly) || !output.open(QIODevice::WriteOnly))
          throw std::runtime_error(
              "Destination is not writable; grant access and retry");
        while (!input.atEnd()) {
          auto bytes = input.read(256 * 1024);
          if (bytes.isEmpty() && input.error() != QFile::NoError)
            throw std::runtime_error("Read failed");
          if (output.write(bytes) != bytes.size())
            throw std::runtime_error("Disk full or write failed");
        }
        if (!output.flush())
          throw std::runtime_error("Disk full or write failed");
        output.close();
        input.close();
        const QString replaceError = replaceAudioFile(tempPath, target);
        if (!replaceError.isEmpty())
          throw std::runtime_error(
              ("Could not replace audio file: " + replaceError).toStdString());
      } else {
        QFile input(file);
        QSaveFile output(target);
        if (!input.open(QIODevice::ReadOnly) ||
            !output.open(QIODevice::WriteOnly))
          throw std::runtime_error(
              "Destination is not writable; grant access and retry");
        while (!input.atEnd()) {
          auto bytes = input.read(256 * 1024);
          if (bytes.isEmpty() && input.error() != QFile::NoError)
            throw std::runtime_error("Read failed");
          if (output.write(bytes) != bytes.size())
            throw std::runtime_error("Disk full or write failed");
        }
        if (!output.commit())
          throw std::runtime_error("Could not publish verified content");
      }
      QFile::remove(file);
      const QFileInfo fi(target);
      return QVariantMap{{"ok", true},
                         {"size", fi.size()},
                         {"mtime", fi.lastModified().toMSecsSinceEpoch()},
                         {"identity", fileIdentity(target)}};
    } catch (const std::exception &e) {
      return QVariantMap{{"error", QString::fromUtf8(e.what())}};
    }
  }));
}
