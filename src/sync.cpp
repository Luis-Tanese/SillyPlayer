#include "sync.h"
#include "contenthash.h"
#include "platformfiles.h"
#include "third_party/qrcodegen.hpp"
#include <QBuffer>
#include <QClipboard>
#include <QCoreApplication>
#include <QCryptographicHash>
#include <QDateTime>
#include <QDir>
#include <QDirIterator>
#include <QFileInfo>
#include <QElapsedTimer>
#include <memory>
#include <QGuiApplication>
#include <QHostInfo>
#include <QJsonArray>
#include <QJsonObject>
#include <QSqlQuery>
#include <QSqlError>
#include <QJsonDocument>
#include <QNetworkInterface>
#include <QNetworkInformation>
#include <QMessageAuthenticationCode>
#include <QtEndian>
#include <QSslCipher>
#include <QProcess>
#include <QRandomGenerator>
#include <QRegularExpression>
#include <QSaveFile>
#include <QStandardPaths>
#ifdef Q_OS_WIN
#include <windows.h>
#endif
#include <QSslCertificate>
#include <QSslKey>
#include <QSslSocket>
#include <QUrl>
#include <QUrlQuery>
#include <QUuid>
#include <QThread>
#include <QThreadPool>
#include <QtConcurrent>
#include <algorithm>
#include <climits>
#include <cmath>
#include <cstring>
#include <openssl/crypto.h>
#include <openssl/ec.h>
#include <openssl/evp.h>
#include <openssl/pem.h>
#include <openssl/x509.h>
#include <zlib.h>
#include <stdexcept>

namespace {
QByteArray json(const QVariant &value) {
  if (!value.isValid() || value.isNull())
    return "null";
  return QJsonDocument::fromVariant(value).toJson(QJsonDocument::Compact);
}
QVariant decode(const QByteArray &data) {
  return QJsonDocument::fromJson(data).toVariant();
}
QString randomToken() {
  QByteArray bytes(32, Qt::Uninitialized);
  for (int i = 0; i < 32; i += 4) {
    auto n = QRandomGenerator::system()->generate();
    memcpy(bytes.data() + i, &n, 4);
  }
  return bytes.toBase64(QByteArray::Base64UrlEncoding |
                        QByteArray::OmitTrailingEquals);
}
QString hashToken(const QString &value) {
  return QString::fromLatin1(
      QCryptographicHash::hash(value.toUtf8(), QCryptographicHash::Sha256)
          .toHex());
}
QString hashFile(const QString &path) {
  QFile file(path);
  if (!file.open(QIODevice::ReadOnly))
    throw std::runtime_error("Could not read a shared media file");
  ContentHash h;
  if (!h.addData(&file))
    throw std::runtime_error("File hashing failed");
  return QString::fromLatin1(h.result().toHex());
}
bool validHash(const QString &hash) {
  return QRegularExpression("^[a-f0-9]{64}$").match(hash).hasMatch();
}
QString filePath(QString path) {
  return QUrl(path).isLocalFile() ? QUrl(path).toLocalFile() : path;
}
QString uuid() { return QUuid::createUuid().toString(QUuid::WithoutBraces); }
QVariantMap hashPrepareBatch(const QVariantList &items, const QVariantMap &byPath,
                             const std::shared_ptr<std::atomic_bool> &stop) {
  QVariantList result, blobs;
  int skipped = 0;
  try {
    // collect unique uncached files to hash in parallel across a bounded worker pool
    struct HashJob { QString path; qint64 size; qint64 mtime; };
    struct HashResult { QString path; QString hash; qint64 size; qint64 mtime; bool ok = false; };
    QHash<QString, HashJob> pendingHashes;
    QHash<QString, QVariantMap> cachedHashes;
    for (const auto &v : items) {
      if (stop && stop->load()) return {{"cancelled", true}};
      const auto item = v.toMap();
      for (const auto &field : {"path", "art"}) {
        const QString path = filePath(item[field].toString());
        if (path.isEmpty() || cachedHashes.contains(path) || pendingHashes.contains(path))
          continue;
        const QFileInfo fi(path);
        if (!fi.isFile())
          continue;
        const auto cached = byPath[path].toMap();
        if (cached["size"].toLongLong() == fi.size() &&
            cached["mtime"].toLongLong() == fi.lastModified().toMSecsSinceEpoch()) {
          cachedHashes.insert(path, {{"hash", cached["hash"].toString()},
                                     {"size", fi.size()},
                                     {"mtime", fi.lastModified().toMSecsSinceEpoch()}});
        } else {
          pendingHashes.insert(path, {path, fi.size(), fi.lastModified().toMSecsSinceEpoch()});
        }
      }
    }
    if (!pendingHashes.isEmpty()) {
      QList<HashJob> jobs = pendingHashes.values();
      QThreadPool pool;
      // keep hashing concurrency modest so desktop UI scrolling stays smooth
      pool.setMaxThreadCount(qBound(1, QThread::idealThreadCount() / 2, 3));
      const QList<HashResult> computed = QtConcurrent::blockingMapped(
          &pool, jobs, [stop](const HashJob &job) -> HashResult {
            if (stop && stop->load()) return {job.path, {}, job.size, job.mtime, false};
            try {
              const QString hash = hashFile(job.path);
              const QFileInfo after(job.path);
              if (!after.isFile() || after.size() != job.size ||
                  after.lastModified().toMSecsSinceEpoch() != job.mtime)
                return {job.path, {}, job.size, job.mtime, false};
              return {job.path, hash, job.size, job.mtime, true};
            } catch (const std::exception &) {
              return {job.path, {}, job.size, job.mtime, false};
            }
          });
      if (stop && stop->load()) return {{"cancelled", true}};
      for (const auto &r : computed) {
        if (!r.ok) {
          // skip unreadable or mid-write files instead of deadlocking the whole prepare queue
          ++skipped;
          continue;
        }
        cachedHashes.insert(r.path, {{"hash", r.hash}, {"size", r.size}, {"mtime", r.mtime}});
      }
    }
    QSet<QString> emittedBlobs;
    for (auto v : items) {
      if (stop && stop->load()) return {{"cancelled", true}};
      auto item = v.toMap();
      auto payload = item["payload"].toMap();
      for (const auto &field : {"path", "art"}) {
        const QString path = filePath(item[field].toString());
        QString hash;
        if (cachedHashes.contains(path)) {
          const auto entry = cachedHashes.value(path);
          hash = entry["hash"].toString();
          const QString kind = field == QString("path") ? "audio" : "art";
          const QString blobKey = kind + ":" + hash;
          if (!emittedBlobs.contains(blobKey)) {
            emittedBlobs.insert(blobKey);
            blobs << QVariantMap{
                {"hash", hash},
                {"path", path},
                {"size", entry["size"]},
                {"mtime", entry["mtime"]},
                {"kind", kind}};
          }
        } else {
          hash = item["previous"]
                     .toMap()
                     .value(field == QString("path") ? "audioHash" : "artHash", "")
                     .toString();
        }
        if (field == QString("path"))
          item["audioHash"] = hash;
        else {
          item["artHash"] = hash;
          if (item["entity"] == "collections" && !payload.isEmpty())
            payload["artHash"] = hash;
        }
      }
      if (item["entity"] == "collections" && !payload.isEmpty())
        item["payload"] = payload;
      result << item;
    }
    return QVariantMap{{"items", result}, {"blobs", blobs}, {"skipped", skipped}};
  } catch (const std::exception &e) {
    return QVariantMap{{"error", QString::fromUtf8(e.what())}};
  }
}
} // namespace
SyncManager::SyncManager(Store *store, QObject *parent, quint16 port)
    : QObject(parent), s(store), server(this), discovery(this), listenPort(port) {
  connect(&discovery, &QUdpSocket::readyRead, this, &SyncManager::handleDiscoveryDatagram);
  if (!s->exec("CREATE TABLE IF NOT EXISTS sync_device_keys(key TEXT PRIMARY KEY,peer TEXT NOT NULL UNIQUE)"))
    throw std::runtime_error("Cannot initialize sync device identities");
  if (!s->exec("CREATE INDEX IF NOT EXISTS sync_blob_path ON sync_blobs(path,mtime)") ||
      !s->exec("CREATE INDEX IF NOT EXISTS sync_audio_hash ON sync_entities(json_extract(payload,'$.audioHash')) WHERE entity='tracks' AND payload<>'null'") ||
      !s->exec("CREATE INDEX IF NOT EXISTS sync_art_hash ON sync_entities(json_extract(payload,'$.artHash')) WHERE payload<>'null'"))
    throw std::runtime_error("Cannot initialize sync lookup indexes");
  // isolate sync file I/O from the global 2-thread pool so UI scans and tag reads never stall
  syncPool.setMaxThreadCount(qBound(4, QThread::idealThreadCount(), 8));
  syncPool.setExpiryTimeout(15000);
  stateDir = QFileInfo(s->db().databaseName()).absolutePath() + "/sync";
  QDir().mkpath(stateDir + "/incoming");
  cleanupStaleIncoming();
  certPath = stateDir + "/certificate.pem";
  keyPath = stateDir + "/private-key.pem";
  server.accept = [this](qintptr fd) { accept(fd); };
  discoveryAllowed = s->setting("syncDiscovery", false).toBool();
  connect(this, &SyncManager::devicesChanged, this, &SyncManager::refreshPairedKeys);
  statusThrottle.start();
  debounce.setInterval(1200);
  debounce.setSingleShot(true);
  connect(&debounce, &QTimer::timeout, this, &SyncManager::prepare);
  // coalesce library refresh notifications during active multi-file sync transfers
  appliedTimer.setInterval(1500);
  appliedTimer.setSingleShot(true);
  connect(&appliedTimer, &QTimer::timeout, this, &SyncManager::flushApplied);
  transferIdleTimer.setInterval(5000);
  transferIdleTimer.setSingleShot(true);
  connect(&transferIdleTimer, &QTimer::timeout, this, &SyncManager::finishTransferActivity);
  // keep LAN listeners updated on packaged builds where QNetworkInformation plugins are absent
  addressRefreshTimer.setInterval(60000);
  connect(&addressRefreshTimer, &QTimer::timeout, this, &SyncManager::refreshAddresses);
  // start expiry timer only while a pairing link is active instead of waking every 5s while idle
  expiry.setInterval(5000);
  connect(&expiry, &QTimer::timeout, this, [this] {
    if (pairUntil <= 0) {
      expiry.stop();
      return;
    }
    if (pairUntil < QDateTime::currentMSecsSinceEpoch()) {
      pairToken.clear();
      pairUntil = 0;
      link.clear();
      qr.clear();
      expiry.stop();
      emit pairingChanged();
      emit changed();
    }
  });
  connect(&worker, &QFutureWatcher<QVariantMap>::finished, this, [this] {
    if (closing || !worker.future().isValid())
      return;
    const auto result = worker.result();
    worker.setFuture({});
    preparing = false;
    if (result.value("cancelled").toBool() || !enabled()) {
      prepareTotal = 0;
      progressValue = -1;
      emitStatus(true);
      return;
    }
    if (result.contains("error")) {
      message = result["error"].toString();
      emitStatus(true);
      return;
    }
    QString err;
    const bool ok = commitPreparedResult(result, &err);
    const qint64 remaining = ok ? s->rows("SELECT COUNT(*) AS n FROM sync_dirty").value(0).toMap()["n"].toLongLong() : 0;
    const bool more = ok && remaining > 0 && enabled();
    preparing = more;
    if (more) {
      if (prepareTotal < remaining) prepareTotal = remaining;
      const qint64 done = qMax<qint64>(0, prepareTotal - remaining);
      progressValue = prepareTotal > 0 ? qBound(0.0, double(done) / double(prepareTotal), 1.0) : -1;
      message = QString("Preparing library for sync (%1/%2)").arg(done).arg(prepareTotal);
    } else {
      prepareTotal = 0;
      progressValue = -1;
      message = ok ? "Ready to sync" : (err.isEmpty() ? QStringLiteral("Could not save sync journal") : err);
    }
    emitStatus(!more);
    // yield briefly between batches so QML painting and scrolling remain smooth
    if (more) QTimer::singleShot(15, this, [this] { preparing = false; prepare(); });
  });
  if (s->setting("syncEnabled", false).toBool())
    QTimer::singleShot(0, this, [this] { setEnabled(true); });
}
SyncManager::~SyncManager() { shutdown(); }
void SyncManager::cleanupStaleIncoming() {
  const qint64 cutoff = QDateTime::currentMSecsSinceEpoch() - 24LL * 60 * 60 * 1000;
  QDirIterator it(stateDir + "/incoming", {"*.part"}, QDir::Files);
  while (it.hasNext()) {
    const QString path = it.next();
    if (it.fileInfo().lastModified().toMSecsSinceEpoch() < cutoff)
      QFile::remove(path);
  }
}
static QHostAddress normalizeAddress(const QHostAddress &address) {
  // unwrap ipv4-mapped ipv6 loopback and LAN addrs so dual-stack sockets never trip subnet checks
  bool ok = false;
  const quint32 v4 = address.toIPv4Address(&ok);
  return ok ? QHostAddress(v4) : address;
}
static bool privateAddress(const QHostAddress &address) {
  const QHostAddress norm = normalizeAddress(address);
  if (norm.protocol() != QAbstractSocket::IPv4Protocol) return false;
  const quint32 ip = norm.toIPv4Address();
  return (ip >> 24) == 10 || (ip >> 20) == 0xac1 || (ip >> 16) == 0xc0a8 || norm.isLinkLocal();
}

bool SyncManager::localPeer(const QHostAddress &peer, const QHostAddress &local) const {
  const QHostAddress normPeer = normalizeAddress(peer);
  const QHostAddress normLocal = normalizeAddress(local);
  if (normPeer.isLoopback()) return normLocal.isNull() || normLocal.isLoopback();
  if (!privateAddress(normPeer)) return false;
  for (auto it = prefixes.cbegin(); it != prefixes.cend(); ++it) {
    const QHostAddress address(it.key());
    if ((normLocal.isNull() || normLocal == address) && normPeer.isInSubnet(address, it.value())) return true;
  }
  return false;
}

void SyncManager::closeListeners() {
  server.close();
  loopback6Server.close();
  qDeleteAll(lanServers);
  lanServers.clear();
  prefixes.clear();
  pairedKeys.clear();
  cachedAddresses.clear();
  emit addressesChanged();
}

void SyncManager::refreshAddresses() {
  if (!enabled()) return;
  QStringList result;
  prefixes.clear();
  for (const auto &iface : QNetworkInterface::allInterfaces()) {
    if (!iface.flags().testFlag(QNetworkInterface::IsUp)) continue;
    for (const auto &entry : iface.addressEntries()) {
      const auto ip = entry.ip();
      if (!privateAddress(ip) || entry.prefixLength() <= 0) continue;
      const auto address = ip.toString();
      if (!lanServers.contains(address)) {
        auto listener = new SyncServer(this);
        listener->accept = server.accept;
        if (!listener->listen(ip, server.serverPort())) {
          if (lanServers.isEmpty()) emit error(listener->errorString());
          delete listener;
          continue;
        }
        lanServers.insert(address, listener);
      }
      prefixes.insert(address, entry.prefixLength());
      result << address;
    }
  }
  for (const auto &address : lanServers.keys())
    if (!prefixes.contains(address)) delete lanServers.take(address);
  // poll faster while waiting for wifi to come up at startup then drop to once per minute
  const int nextInterval = lanServers.isEmpty() ? 10000 : 60000;
  if (addressRefreshTimer.interval() != nextInterval) addressRefreshTimer.setInterval(nextInterval);
  // always keep loopback at the end so users on isolated wifi can still pair over USB
  if (!result.contains("127.0.0.1")) result << "127.0.0.1";
  if (result != cachedAddresses) {
    cachedAddresses = result;
    emit addressesChanged();
  }
}
QStringList SyncManager::addresses() const { return cachedAddresses; }
void SyncManager::emitStatus(bool force) {
  if (!force && statusThrottle.isValid() && statusThrottle.elapsed() < 250)
    return;
  statusThrottle.restart();
  emit statusChanged();
  emit changed();
}
void SyncManager::noteTransferActivity(const QString &detail, bool countFile) {
  const bool wasBusy = busy();
  transferring = true;
  if (countFile) ++transferFiles;
  transferIdleTimer.start();
  if (!preparing && !scopedPreparing && !resolving) {
    if (!detail.isEmpty()) message = detail;
    else if (transferFiles > 0)
      message = QString("Syncing with phone · %1 %2 transferred")
                    .arg(transferFiles)
                    .arg(transferFiles == 1 ? QStringLiteral("file") : QStringLiteral("files"));
    else message = "Syncing with phone…";
  }
  emitStatus(!wasBusy);
}
void SyncManager::finishTransferActivity() {
  transferIdleTimer.stop();
  const bool wasTransferring = transferring;
  transferring = false;
  transferFiles = 0;
  if (wasTransferring && !preparing && !scopedPreparing && !exchanging && !resolving && enabled()) {
    progressValue = -1;
    message = "Ready to sync";
  }
  flushApplied();
  if (wasTransferring) emitStatus(true);
}
void SyncManager::scheduleApplied() {
  pendingApplied = true;
  if (!appliedTimer.isActive()) appliedTimer.start();
}
void SyncManager::flushApplied() {
  appliedTimer.stop();
  if (!pendingApplied) return;
  pendingApplied = false;
  emit applied();
}
void SyncManager::touchPeerLastSeen(const QString &peer) {
  const qint64 now = QDateTime::currentMSecsSinceEpoch();
  if (now - lastSeenWritten.value(peer, 0) < 30000) return;
  lastSeenWritten.insert(peer, now);
  s->exec("UPDATE sync_peers SET lastSeen=? WHERE id=?", {now, peer});
}
bool SyncManager::hasNonCounterDirty() const {
  return !s->rows("SELECT key FROM sync_dirty WHERE entity NOT IN ('counters','plays') LIMIT 1").isEmpty();
}
bool SyncManager::hasDirtyForOperations(const QVariantList &operations) const {
  QSqlQuery q(s->db());
  q.prepare("SELECT 1 FROM sync_dirty WHERE entity=? AND key=? LIMIT 1");
  for (const auto &v : operations) {
    const auto op = v.toMap();
    const QString entity = op["entity"].toString();
    const QString key = op["key"].toString();
    if (entity == "counters" || entity == "plays" || key.isEmpty()) continue;
    q.bindValue(0, entity);
    q.bindValue(1, key);
    if (q.exec() && q.next()) return true;
  }
  return false;
}
QVariantList SyncManager::devices() const {
  return s->rows("SELECT id,name,lastSeen,ack FROM sync_peers ORDER BY name");
}
QVariantList SyncManager::conflicts() const {
  auto rows = s->rows("SELECT id,peer,entity,key,fields,local,remote,revision "
                      "FROM sync_conflicts ORDER BY rowid");
  for (auto &v : rows) {
    auto c = v.toMap();
    if (c["entity"] == "orders") {
      c["label"] =
          s->rows("SELECT name FROM collections WHERE id=?", {c["key"]})
              .value(0)
              .toMap()
              .value("name", "Playlist order");
      for (const auto &side : QStringList{"local", "remote"}) {
        QStringList titles;
        for (const auto &id :
             decode(c[side].toByteArray()).toMap()["entries"].toList())
          titles << s->rows("SELECT t.title FROM members m JOIN tracks t ON "
                            "t.id=m.track WHERE m.id=?",
                            {id})
                        .value(0)
                        .toMap()
                        .value("title", "Removed song")
                        .toString();
        c[side + "Order"] = titles;
      }
    }
    v = c;
  }
  return rows;
}
void SyncManager::initializeTls() {
  if (!QFileInfo::exists(certPath) || !QFileInfo::exists(keyPath)) {
    EVP_PKEY_CTX *context = EVP_PKEY_CTX_new_id(EVP_PKEY_EC, nullptr);
    EVP_PKEY *key = nullptr;
    X509 *certificate = X509_new();
    bool ok = context && certificate && EVP_PKEY_keygen_init(context) > 0 &&
              EVP_PKEY_CTX_set_ec_paramgen_curve_nid(
                  context, NID_X9_62_prime256v1) > 0 &&
              EVP_PKEY_keygen(context, &key) > 0;
    if (ok) {
      X509_set_version(certificate, 2);
      ASN1_INTEGER_set(X509_get_serialNumber(certificate),
                       QRandomGenerator::system()->bounded(1, INT_MAX));
      X509_gmtime_adj(X509_get_notBefore(certificate), -3600);
      X509_gmtime_adj(X509_get_notAfter(certificate), 10L * 365 * 86400);
      X509_set_pubkey(certificate, key);
      auto name = X509_get_subject_name(certificate);
      X509_NAME_add_entry_by_txt(
          name, "CN", MBSTRING_ASC,
          reinterpret_cast<const unsigned char *>("SillyPlayer"), -1, -1, 0);
      X509_set_issuer_name(certificate, name);
      ok = X509_sign(certificate, key, EVP_sha256()) > 0;
    }
    BIO *cert = BIO_new(BIO_s_mem()), *privateKey = BIO_new(BIO_s_mem());
    if (ok)
      ok = PEM_write_bio_X509(cert, certificate) &&
           PEM_write_bio_PrivateKey(privateKey, key, nullptr, nullptr, 0,
                                    nullptr, nullptr);
    auto write = [&](BIO *bio, const QString &path) {
      char *data = nullptr;
      const auto size = BIO_get_mem_data(bio, &data);
      QSaveFile out(path);
      if (!out.open(QIODevice::WriteOnly))
        return false;
      out.setPermissions(QFile::ReadOwner | QFile::WriteOwner);
      return out.write(data, size) == size && out.commit();
    };
    if (ok)
      ok = write(cert, certPath) && write(privateKey, keyPath);
    BIO_free(cert);
    BIO_free(privateKey);
    X509_free(certificate);
    EVP_PKEY_free(key);
    EVP_PKEY_CTX_free(context);
    if (!ok)
      throw std::runtime_error("Could not create sync certificate");
  }
  QFile cert(certPath), key(keyPath);
  if (!cert.open(QIODevice::ReadOnly) || !key.open(QIODevice::ReadOnly))
    throw std::runtime_error("Cannot read sync identity");
  QSslCertificate certificate(cert.readAll());
  QSslKey privateKey(key.readAll(), QSsl::Ec);
  if (certificate.isNull() || privateKey.isNull())
    throw std::runtime_error("Invalid sync identity");
  tls = QSslConfiguration::defaultConfiguration();
  tls.setLocalCertificate(certificate);
  tls.setPrivateKey(privateKey);
  tls.setProtocol(QSsl::TlsV1_2OrLater);
  QList<QSslCipher> suites;
  for (const auto &cipher : QSslConfiguration::supportedCiphers()) {
    const auto name = cipher.name();
    if (name == "TLS_AES_128_GCM_SHA256" || name == "TLS_AES_256_GCM_SHA384" ||
        name == "TLS_CHACHA20_POLY1305_SHA256" || name == "ECDHE-ECDSA-AES128-GCM-SHA256" ||
        name == "ECDHE-ECDSA-AES256-GCM-SHA384" || name == "ECDHE-ECDSA-CHACHA20-POLY1305")
      suites << cipher;
  }
  // windows schannel hands back a placeholder cipher list and negotiates OS TLS suites itself
  const bool schannelBackend =
      QSslSocket::activeBackend().compare(QLatin1String("schannel"), Qt::CaseInsensitive) == 0;
  if (!suites.isEmpty())
    tls.setCiphers(suites);
  else if (!schannelBackend)
    throw std::runtime_error("No supported sync cipher");
  tls.setPeerVerifyMode(QSslSocket::VerifyNone);
  fingerprint = QString::fromLatin1(
      certificate.digest(QCryptographicHash::Sha256).toHex());
}
void SyncManager::setEnabled(bool value) {
  if (closing)
    return;
  if (value && !server.isListening()) {
    try {
      prepareStop = std::make_shared<std::atomic_bool>(false);
      initializeTls();
      if (!server.listen(QHostAddress::LocalHost, listenPort))
        throw std::runtime_error(server.errorString().toStdString());
      // best-effort ::1 mirror in case adb reverse resolves localhost to ipv6 on windows or linux
      loopback6Server.accept = server.accept;
      loopback6Server.listen(QHostAddress::LocalHostIPv6, server.serverPort());
      refreshPairedKeys();
      if (QNetworkInformation::loadDefaultBackend())
        connect(QNetworkInformation::instance(), &QNetworkInformation::reachabilityChanged,
                this, &SyncManager::refreshAddresses, Qt::UniqueConnection);
      refreshAddresses();
      addressRefreshTimer.start();
      if (discoveryAllowed) startDiscovery();
      // avoid hashing the entire library on toggle so selective sync stays instant
      message = "Ready to sync";
    } catch (const std::exception &e) {
      message = QString::fromUtf8(e.what());
      emit error(message);
    }
  } else if (!value) {
    prepareStop->store(true);
    debounce.stop();
    appliedTimer.stop();
    transferIdleTimer.stop();
    addressRefreshTimer.stop();
    pendingApplied = false;
    transferring = false;
    transferFiles = 0;
    progressValue = -1;
    prepareTotal = 0;
    stopDiscovery();
    closeListeners();
    for (auto socket : QSet<QSslSocket *>(sockets))
      socket->disconnectFromHost();
    pairToken.clear();
    pairUntil = 0;
    expiry.stop();
    legacyRepairRan = false;
    link.clear();
    qr.clear();
    message = "Sync is off";
    emit pairingChanged();
  }
  s->setSetting("syncEnabled", enabled());
  emitStatus(true);
}
void SyncManager::pair(const QString &address, const QString &replacement) {
  if (!enabled())
    setEnabled(true);
  if (!enabled())
    return;
  refreshAddresses();
  if (!addresses().contains(address))
    return;
  if (!replacement.isEmpty() && s->rows("SELECT id FROM sync_peers WHERE id=?", {replacement}).isEmpty()) return;
  pairReplacement = replacement;
  pairToken = randomToken();
  pairUntil = QDateTime::currentMSecsSinceEpoch() + 300000;
  expiry.start();
  QUrl url;
  url.setScheme("sillyplayer");
  url.setHost("pair");
  QUrlQuery query;
  query.addQueryItem("v", "1");
  query.addQueryItem("host",
                     address + ":" + QString::number(server.serverPort()));
  query.addQueryItem("fp", fingerprint);
  query.addQueryItem("token", pairToken);
  url.setQuery(query);
  link = url.toString(QUrl::FullyEncoded);
  // medium ECC plus a chunky 5-module white border so phone cameras stop fighting monitor moire
  const auto code = qrcodegen::QrCode::encodeText(link.toUtf8().constData(),
                                                  qrcodegen::QrCode::Ecc::MEDIUM);
  QString svg =
      QString(
          "<svg xmlns='http://www.w3.org/2000/svg' shape-rendering='crispEdges' viewBox='-5 -5 %1 %1'><path "
          "fill='#ffffff' d='M-5-5h%1v%1H-5z'/><path fill='#000000' d='")
          .arg(code.getSize() + 10);
  for (int y = 0; y < code.getSize(); ++y)
    for (int x = 0; x < code.getSize(); ++x)
      if (code.getModule(x, y))
        svg += QString("M%1,%2h1v1h-1z").arg(x).arg(y);
  svg += "'/></svg>";
  qr = "data:image/svg+xml;base64," + svg.toUtf8().toBase64();
  emit pairingChanged();
  emit changed();
}
void SyncManager::copyLink() { QGuiApplication::clipboard()->setText(link); }
void SyncManager::revoke(const QString &id) {
  s->exec("DELETE FROM sync_device_keys WHERE peer=?", {id});
  s->exec("DELETE FROM sync_peers WHERE id=?", {id});
  s->exec("DELETE FROM sync_conflicts WHERE peer=?", {id});
  lastSeenWritten.remove(id);
  // kick revoked devices out the door right away and sweep their half-finished uploads
  refreshPairedKeys();
  for (auto socket : QSet<QSslSocket *>(sockets)) {
    if (socket && socket->property("peerId").toString() == id)
      socket->abort();
  }
  QDir incoming(stateDir + "/incoming");
  for (const auto &entry : incoming.entryList({id + "-*.part"}, QDir::Files))
    incoming.remove(entry);
  emit devicesChanged();
  emit conflictsChanged();
  emit changed();
}
void SyncManager::markDirty() {
  if (!enabled() || debounce.isActive() || preparing || scopedPreparing)
    return;
  // only auto-prepare small incremental edits when a full-library peer exists
  // selective peers hash only the songs they request on demand
  if (s->rows("SELECT 1 FROM sync_peers WHERE ack>0 LIMIT 1").isEmpty())
    return;
  const qint64 dirtyCount = s->rows("SELECT COUNT(*) AS n FROM sync_dirty").value(0).toMap()["n"].toLongLong();
  if (dirtyCount > 0 && dirtyCount <= 50)
    debounce.start();
}
QVariantMap SyncManager::wire(const QString &entity, const QString &key,
                              const QVariantMap &) const {
  if (entity == "tracks") {
    auto t =
        s->rows(
             "SELECT * FROM tracks WHERE id=? AND deleted=0 AND mergedInto=''",
             {key})
            .value(0)
            .toMap();
    if (t.isEmpty())
      return {};
    QVariantMap p;
    p["audioSize"] = QFileInfo(t["path"].toString()).size();
    for (const auto &field :
         {"id", "title", "artist", "album", "albumArtist", "genre", "year",
          "number", "disc", "duration", "speed", "volumePercent", "sourceUrl",
          "uploader", "videoTitle", "videoId", "sourceProvider", "sourceItemId",
          "added"})
      p[field] =
          t[field].isNull()
              ? ((QStringList{"year", "number", "disc", "duration", "added"}.contains(
                     field))
                     ? QVariant(0)
                     : (QString(field) == "speed" ? QVariant(1)
                        : QString(field) == "volumePercent"
                            ? QVariant(100)
                            : QVariant(QString(""))))
              : t[field];
    p["nightcore"] = t["nightcore"].toBool();
    p["fileName"] = QFileInfo(t["path"].toString()).fileName();
    if (p["fileName"].toString().isEmpty() ||
        t["path"].toString().startsWith("sync://"))
      p["fileName"] = key + ".mp3";
    return p;
  }
  if (entity == "collections") {
    auto c =
        s->rows("SELECT id,name,kind,art FROM collections WHERE id=?", {key})
            .value(0)
            .toMap();
    if (c.isEmpty())
      return {};
    c.remove("art");
    return c;
  }
  if (entity == "orders") {
    if (s->rows("SELECT id FROM collections WHERE id=?", {key}).isEmpty())
      return {};
    QVariantList entries;
    for (const auto &v : s->rows(
             "SELECT id FROM members WHERE collection=? ORDER BY position,id",
             {key}))
      entries << v.toMap()["id"];
    return {{"id", key}, {"entries", entries}};
  }
  if (entity == "members")
    return s->rows("SELECT id,collection,track FROM members WHERE id=?", {key})
        .value(0)
        .toMap();
  if (entity == "likes")
    return s->rows("SELECT track FROM likes WHERE track=?", {key})
        .value(0)
        .toMap();
  if (entity == "lyrics")
    return s->rows("SELECT track,lyrics,isSynced,source,offsetMs,picked,suppressed,fetchedAt,updatedAt "
                   "FROM track_lyrics WHERE track=?", {key})
        .value(0)
        .toMap();
  if (entity == "counters")
    return s
        ->rows("SELECT device,component,track,milliseconds,plays,lastPlayed "
               "FROM sync_counters WHERE device||':'||component=?",
               {key})
        .value(0)
        .toMap();
  if (entity == "plays") {
    auto p = s->rows("SELECT session,track,playedAt FROM listening_plays WHERE "
                     "session=?",
                     {key})
                 .value(0)
                 .toMap();
    if (!p.isEmpty()) {
      p["qualified"] = true;
      p["heardMs"] = 0;
    }
    return p;
  }
  return {};
}
QVariantList SyncManager::buildPrepareItems(const QVariantList &dirtyRows) const {
  QVariantList items;
  items.reserve(dirtyRows.size());
  for (auto value : dirtyRows) {
    auto item = value.toMap();
    const auto entity = item["entity"].toString(), key = item["key"].toString();
    auto payload = wire(entity, key);
    item["payload"] = payload.isEmpty() ? QVariant() : QVariant(payload);
    if (entity == "tracks") {
      auto t = s->rows("SELECT path,art FROM tracks WHERE id=?", {key})
                   .value(0)
                   .toMap();
      item["path"] = t["path"];
      item["art"] = t["art"];
      auto old = s->rows("SELECT payload FROM sync_entities WHERE "
                         "entity='tracks' AND key=?",
                         {key})
                     .value(0)
                     .toMap();
      item["previous"] = decode(old["payload"].toByteArray());
    } else if (entity == "collections") {
      item["art"] = s->rows("SELECT art FROM collections WHERE id=?", {key})
                        .value(0)
                        .toMap()["art"];
      item["previous"] = decode(s->rows("SELECT payload FROM sync_entities "
                                        "WHERE entity='collections' AND key=?",
                                        {key})
                                    .value(0)
                                    .toMap()["payload"]
                                    .toByteArray());
    }
    items << item;
  }
  return items;
}
bool SyncManager::commitPreparedResult(const QVariantMap &result, QString *errorOut) {
  if (!s->db().transaction()) {
    if (errorOut) *errorOut = "Cannot update sync journal";
    return false;
  }
  bool ok = true;
  try {
    for (auto value : result["blobs"].toList()) {
      const auto b = value.toMap();
      ok = s->exec(
               "INSERT INTO sync_blobs(hash,path,size,mtime,kind) "
               "VALUES(?,?,?,?,?) ON CONFLICT(hash) DO UPDATE SET "
               "path=excluded.path,size=excluded.size,mtime=excluded.mtime",
               {b["hash"], b["path"], b["size"], b["mtime"], b["kind"]}) &&
           ok;
    }
    const QString localAuthor = s->setting("libraryIdentity").toString();
    for (auto value : result["items"].toList()) {
      const auto item = value.toMap();
      const bool checkGen = item.contains("generation") && item["generation"].toLongLong() > 0;
      if (checkGen) {
        const auto dirty =
            s->rows("SELECT generation FROM sync_dirty WHERE entity=? AND key=?",
                    {item["entity"], item["key"]})
                .value(0)
                .toMap();
        if (dirty["generation"] != item["generation"])
          continue;
      }
      auto payload = item["payload"];
      if (item["entity"] == "tracks" && payload.isValid()) {
        auto p = payload.toMap();
        const auto pending = s->rows("SELECT desired,actual FROM "
                                     "sync_media_pending WHERE track=?",
                                     {item["key"]})
                                 .value(0)
                                 .toMap();
        auto hash = item["audioHash"].toString();
        if (!pending.isEmpty()) {
          if (hash == pending["actual"].toString()) {
            hash = pending["desired"].toString();
            p["audioSize"] =
                decode(s->rows("SELECT payload FROM sync_entities WHERE "
                               "entity='tracks' AND key=?",
                               {item["key"]})
                           .value(0)
                           .toMap()["payload"]
                           .toByteArray())
                    .toMap()
                    .value("audioSize", p["audioSize"]);
          } else
            s->exec("DELETE FROM sync_media_pending WHERE track=?",
                    {item["key"]});
        }
        p["audioHash"] = hash;
        p["artHash"] = item["artHash"];
        payload = p;
      }
      commitEntity(item["entity"].toString(), item["key"].toString(), payload,
                   localAuthor);
      if (checkGen) {
        ok = s->exec("DELETE FROM sync_dirty WHERE entity=? AND key=? AND "
                     "generation=?",
                     {item["entity"], item["key"], item["generation"]}) &&
             ok;
      } else {
        ok = s->exec("DELETE FROM sync_dirty WHERE entity=? AND key=?",
                     {item["entity"], item["key"]}) &&
             ok;
      }
    }
  } catch (const std::exception &e) {
    ok = false;
    if (errorOut) *errorOut = QString::fromUtf8(e.what());
  }
  if (ok) ok = s->db().commit();
  if (!ok) s->db().rollback();
  return ok;
}
void SyncManager::prepare() {
  if (closing || preparing || scopedPreparing || exchanging || resolving || maintenance())
    return;
  // run the legacy upload availability repair pass once instead of on every batch
  if (!legacyRepairRan) {
    legacyRepairRan = true;
    for (const auto &value : s->rows("SELECT t.id,b.path,b.size,b.mtime FROM tracks t JOIN sync_entities e ON e.entity='tracks' AND e.key=t.id JOIN sync_blobs b ON b.hash=json_extract(e.payload,'$.audioHash') AND b.kind='audio' WHERE t.available=0 AND t.deleted=0 AND t.path=b.path")) {
      const auto row=value.toMap(); const QFileInfo file(row["path"].toString());
      if (file.isFile() && file.size()==row["size"].toLongLong() && file.lastModified().toMSecsSinceEpoch()==row["mtime"].toLongLong())
        s->exec("UPDATE tracks SET available=1 WHERE id=?", {row["id"]});
    }
  }
  auto dirty = s->rows("SELECT * FROM sync_dirty ORDER BY CASE entity WHEN "
                       "'tracks' THEN 0 WHEN 'collections' THEN 1 WHEN "
                       "'members' THEN 2 WHEN 'orders' THEN 3 ELSE 4 END,key LIMIT 60");
  if (dirty.isEmpty()) {
    prepareTotal = 0;
    progressValue = -1;
    message = "Ready to sync";
    emitStatus(true);
    return;
  }
  const qint64 remaining = s->rows("SELECT COUNT(*) AS n FROM sync_dirty").value(0).toMap()["n"].toLongLong();
  if (prepareTotal <= 0 || remaining > prepareTotal) prepareTotal = remaining;
  const qint64 done = qMax<qint64>(0, prepareTotal - remaining);
  preparing = true;
  progressValue = prepareTotal > 0 ? qBound(0.0, double(done) / double(prepareTotal), 1.0) : -1;
  message = QString("Preparing library for sync (%1/%2)").arg(done).arg(prepareTotal);
  emitStatus(false);
  QVariantList items = buildPrepareItems(dirty);
  // only this bounded batch's paths are needed, retaining every historical blob on each pass made preparation memory grow with the whole library
  QSet<QString> paths;
  for (const auto &value : items) {
    const auto item = value.toMap();
    if (!item["path"].toString().isEmpty()) paths.insert(item["path"].toString());
    const auto art = filePath(item["art"].toString());
    if (!art.isEmpty()) paths.insert(art);
  }
  QVariantMap byPath;
  for (const auto &path : paths) {
    const auto row = s->rows("SELECT * FROM sync_blobs WHERE path=? ORDER BY mtime DESC LIMIT 1", {path}).value(0);
    if (row.isValid()) byPath[path] = row;
  }
  const auto stop = prepareStop;
  worker.setFuture(QtConcurrent::run(&syncPool, [items, byPath, stop] {
    return hashPrepareBatch(items, byPath, stop);
  }));
}
QVariantMap SyncManager::catalog() const {
  QVariantList tracks;
  {
    QSqlQuery q(s->db());
    q.setForwardOnly(true);
    if (q.exec("SELECT id,title,artist,album,duration,size,available,path FROM tracks "
               "WHERE deleted=0 AND mergedInto='' ORDER BY added DESC,title COLLATE NOCASE")) {
      while (q.next()) {
        const QString path = q.value(7).toString();
        const qint64 size = q.value(5).toLongLong();
        tracks << QVariantMap{
            {"id", q.value(0).toString()},
            {"title", q.value(1).toString()},
            {"artist", q.value(2).toString()},
            {"album", q.value(3).toString()},
            {"duration", q.value(4).toDouble()},
            {"audioSize", size > 0 ? size : (path.startsWith("sync://") ? 0 : QFileInfo(path).size())},
            {"available", q.value(6).toBool() && !path.startsWith("sync://")},
        };
      }
    }
  }
  QHash<QString, QVariantList> membersByCollection;
  {
    QSqlQuery q(s->db());
    q.setForwardOnly(true);
    if (q.exec("SELECT collection,track FROM members ORDER BY position,id")) {
      while (q.next()) {
        membersByCollection[q.value(0).toString()] << q.value(1).toString();
      }
    }
  }
  QVariantList collections;
  {
    QSqlQuery q(s->db());
    q.setForwardOnly(true);
    if (q.exec("SELECT id,name,kind FROM collections ORDER BY name COLLATE NOCASE")) {
      while (q.next()) {
        const QString id = q.value(0).toString();
        collections << QVariantMap{
            {"id", id},
            {"name", q.value(1).toString()},
            {"kind", q.value(2).toString()},
            {"trackIds", membersByCollection.value(id)},
        };
      }
    }
  }
  return {{"deviceId", s->setting("libraryIdentity")},
          {"tracks", tracks},
          {"collections", collections}};
}
bool SyncManager::commitLightweightScope(const QStringList &trackIds,
                                         const QStringList &collectionIds,
                                         bool includeLikes) {
  if (!s->db().transaction()) return false;
  bool ok = true;
  const QString localAuthor = s->setting("libraryIdentity").toString();
  try {
    auto ensureCommitted = [&](const QString &entity, const QString &key) {
      const bool dirty = !s->rows("SELECT 1 FROM sync_dirty WHERE entity=? AND key=? LIMIT 1",
                                  {entity, key}).isEmpty();
      const bool hasEntity = !s->rows("SELECT 1 FROM sync_entities WHERE entity=? AND key=? LIMIT 1",
                                      {entity, key}).isEmpty();
      if (!dirty && hasEntity) return;
      const auto payload = wire(entity, key);
      if (payload.isEmpty() && !hasEntity && !dirty) return;
      commitEntity(entity, key, payload.isEmpty() ? QVariant() : QVariant(payload), localAuthor);
      if (dirty) s->exec("DELETE FROM sync_dirty WHERE entity=? AND key=?", {entity, key});
    };
    for (const auto &cid : collectionIds) {
      for (const auto &row : s->rows("SELECT id FROM members WHERE collection=?", {cid}))
        ensureCommitted("members", row.toMap()["id"].toString());
      ensureCommitted("orders", cid);
    }
    if (includeLikes) {
      for (const auto &tid : trackIds)
        ensureCommitted("likes", tid);
    }
    for (const auto &tid : trackIds)
      ensureCommitted("lyrics", tid);
  } catch (const std::exception &) {
    ok = false;
  }
  if (ok) ok = s->db().commit();
  if (!ok) s->db().rollback();
  return ok;
}
QVariantMap SyncManager::scopedSnapshot(const QStringList &trackIds,
                                        const QStringList &collectionIds,
                                        bool includeLikes) const {
  QSet<QString> trackSet(trackIds.begin(), trackIds.end());
  QSet<QString> collectionSet(collectionIds.begin(), collectionIds.end());
  QStringList memberIds;
  for (const auto &cid : collectionSet) {
    for (const auto &row : s->rows("SELECT id,track FROM members WHERE collection=? ORDER BY position,id", {cid})) {
      const auto m = row.toMap();
      memberIds << m["id"].toString();
      trackSet.insert(m["track"].toString());
    }
  }
  QVariantList changes;
  auto appendEntity = [&](const QString &entity, const QString &key) {
    const auto row = s->rows("SELECT revision,payload FROM sync_entities WHERE entity=? AND key=?",
                             {entity, key}).value(0).toMap();
    if (row.isEmpty()) return;
    changes << QVariantMap{{"revision", row["revision"].toLongLong()},
                           {"entity", entity},
                           {"key", key},
                           {"payload", decode(row["payload"].toByteArray())}};
  };
  for (const auto &tid : trackSet) appendEntity("tracks", tid);
  for (const auto &cid : collectionSet) appendEntity("collections", cid);
  for (const auto &mid : memberIds) appendEntity("members", mid);
  for (const auto &cid : collectionSet) appendEntity("orders", cid);
  if (includeLikes) {
    for (const auto &tid : trackSet) appendEntity("likes", tid);
  }
  for (const auto &tid : trackSet) appendEntity("lyrics", tid);
  return {{"changes", changes}, {"deviceId", s->setting("libraryIdentity")}};
}
void SyncManager::handleScopedPull(QSslSocket *socket, const QStringList &requestedTracks,
                                   const QStringList &requestedCollections, bool includeLikes) {
  if (maintenance()) {
    reply(socket, 503, {{"error", "Library maintenance is in progress"}, {"retry", true}});
    return;
  }
  if (preparing || scopedPreparing || exchanging || resolving) {
    reply(socket, 503, {{"error", "Preparing selected music"}, {"retry", true}});
    return;
  }
  noteTransferActivity("Preparing selected music…", false);
  QSet<QString> collectionSet;
  for (const auto &cid : requestedCollections) {
    if (!cid.isEmpty() && cid.size() <= 200) collectionSet.insert(cid);
  }
  QSet<QString> trackSet;
  for (const auto &tid : requestedTracks) {
    if (!tid.isEmpty() && tid.size() <= 200) trackSet.insert(tid);
  }
  for (const auto &cid : collectionSet) {
    for (const auto &row : s->rows("SELECT track FROM members WHERE collection=?", {cid}))
      trackSet.insert(row.toMap()["track"].toString());
  }
  const QStringList expandedTracks = trackSet.values();
  const QStringList expandedCollections = collectionSet.values();
  // collect only tracks and collections inside this scope that are dirty or not yet hashed
  QVariantList needPrep;
  QSqlQuery dirtyQ(s->db()), entityQ(s->db()), trackExistsQ(s->db()), colExistsQ(s->db());
  dirtyQ.prepare("SELECT generation FROM sync_dirty WHERE entity=? AND key=? LIMIT 1");
  entityQ.prepare("SELECT 1 FROM sync_entities WHERE entity=? AND key=? LIMIT 1");
  trackExistsQ.prepare("SELECT 1 FROM tracks WHERE id=? AND deleted=0 AND mergedInto='' LIMIT 1");
  colExistsQ.prepare("SELECT 1 FROM collections WHERE id=? LIMIT 1");
  auto checkScopeItem = [&](const QString &entity, const QString &key, QSqlQuery &existsQ) {
    dirtyQ.bindValue(0, entity);
    dirtyQ.bindValue(1, key);
    qint64 gen = 0;
    const bool isDirty = dirtyQ.exec() && dirtyQ.next();
    if (isDirty) gen = dirtyQ.value(0).toLongLong();
    entityQ.bindValue(0, entity);
    entityQ.bindValue(1, key);
    const bool hasEntity = entityQ.exec() && entityQ.next();
    if (isDirty) {
      needPrep << QVariantMap{{"entity", entity}, {"key", key}, {"generation", gen}};
    } else if (!hasEntity) {
      existsQ.bindValue(0, key);
      if (existsQ.exec() && existsQ.next())
        needPrep << QVariantMap{{"entity", entity}, {"key", key}, {"generation", 0}};
    }
  };
  for (const auto &tid : expandedTracks) checkScopeItem("tracks", tid, trackExistsQ);
  for (const auto &cid : expandedCollections) checkScopeItem("collections", cid, colExistsQ);
  if (needPrep.isEmpty()) {
    commitLightweightScope(expandedTracks, expandedCollections, includeLikes);
    reply(socket, 200, scopedSnapshot(expandedTracks, expandedCollections, includeLikes));
    return;
  }
  const int totalNeed = needPrep.size();
  const bool partial = totalNeed > 100;
  QVariantList batch = partial ? needPrep.mid(0, 100) : needPrep;
  QVariantList items = buildPrepareItems(batch);
  QSet<QString> paths;
  for (const auto &value : items) {
    const auto item = value.toMap();
    if (!item["path"].toString().isEmpty()) paths.insert(item["path"].toString());
    const auto art = filePath(item["art"].toString());
    if (!art.isEmpty()) paths.insert(art);
  }
  QVariantMap byPath;
  for (const auto &path : paths) {
    const auto row = s->rows("SELECT * FROM sync_blobs WHERE path=? ORDER BY mtime DESC LIMIT 1", {path}).value(0);
    if (row.isValid()) byPath[path] = row;
  }
  scopedPreparing = true;
  message = QString("Preparing selected music (0/%1)").arg(totalNeed);
  emitStatus(false);
  auto watcher = new QFutureWatcher<QVariantMap>(this);
  QPointer<QSslSocket> connection(socket);
  const auto stop = prepareStop;
  connect(watcher, &QFutureWatcher<QVariantMap>::finished, this,
          [this, watcher, connection, expandedTracks, expandedCollections, includeLikes, partial, totalNeed] {
            const auto result = watcher->result();
            watcher->deleteLater();
            scopedPreparing = false;
            if (closing || result.value("cancelled").toBool()) {
              emitStatus(true);
              return;
            }
            if (result.contains("error")) {
              emitStatus(true);
              if (connection) reply(connection, 500, result);
              return;
            }
            QString err;
            const bool ok = commitPreparedResult(result, &err);
            if (!ok) {
              emitStatus(true);
              if (connection) reply(connection, 500, {{"error", err.isEmpty() ? QStringLiteral("Could not prepare selected music") : err}});
              return;
            }
            if (partial) {
              message = QString("Preparing selected music (%1 remaining)").arg(qMax(0, totalNeed - 100));
              emitStatus(false);
              if (connection) {
                reply(connection, 503,
                      {{"error", QString("Preparing selected music (%1 remaining)").arg(qMax(0, totalNeed - 100))},
                       {"retry", true}});
              }
              return;
            }
            commitLightweightScope(expandedTracks, expandedCollections, includeLikes);
            emitStatus(false);
            if (connection)
              reply(connection, 200, scopedSnapshot(expandedTracks, expandedCollections, includeLikes));
          });
  watcher->setFuture(QtConcurrent::run(&syncPool, [items, byPath, stop] {
    return hashPrepareBatch(items, byPath, stop);
  }));
}
qint64 SyncManager::commitEntity(const QString &entity, const QString &key,
                                 const QVariant &payload,
                                 const QString &author, bool force) {
  auto previous = s->rows("SELECT revision,payload FROM sync_entities WHERE "
                          "entity=? AND key=?",
                          {entity, key})
                      .value(0)
                      .toMap();
  const auto encoded = json(payload);
  if (!force && previous["payload"].toByteArray() == encoded)
    return previous["revision"].toLongLong();
  if (!s->exec(
          "INSERT INTO sync_changes(entity,key,payload,author) VALUES(?,?,?,?)",
          {entity, key, QString::fromUtf8(encoded), author}))
    throw std::runtime_error(s->error().toStdString());
  const auto revision = s->rows("SELECT last_insert_rowid() AS id")
                            .first()
                            .toMap()["id"]
                            .toLongLong();
  if (!s->exec("INSERT INTO sync_entities VALUES(?,?,?,?,?) ON "
               "CONFLICT(entity,key) DO UPDATE SET "
               "revision=excluded.revision,payload=excluded.payload,author="
               "excluded.author",
               {entity, key, revision, QString::fromUtf8(encoded), author}))
    throw std::runtime_error(s->error().toStdString());
  // pending choices stay aligned with the latest desktop snapshot
  // callers pass the displayed revision when resolving, so stale clicks cannot overwrite it
  s->exec("UPDATE sync_conflicts SET local=?,revision=? WHERE entity=? AND key=?",
          {QString::fromUtf8(encoded), revision, entity, key});
  return revision;
}
QVariantMap SyncManager::changes(qint64 cursor, int limit) const {
  // stream the journal instead of first retaining hundreds of potentially large playlist-order payloads
  // the cursor advances only for rows in this page
  QSqlQuery query(s->db());
  query.setForwardOnly(true);
  query.prepare("SELECT revision,entity,key,payload FROM sync_changes WHERE revision>? ORDER BY revision LIMIT ?");
  query.addBindValue(cursor);
  query.addBindValue(qBound(1, limit, 500) + 1);
  if (!query.exec()) return {{"error", "Cannot read sync journal"}};
  QVariantList rows;
  qint64 last = cursor, bytes = 0;
  bool more = false;
  while (query.next()) {
    const auto payload = query.value(3).toByteArray();
    const qint64 rowBytes = payload.size() + query.value(1).toString().size() + query.value(2).toString().size() + 128;
    if (rows.size() >= qBound(1, limit, 500) || (!rows.isEmpty() && bytes + rowBytes > 1024 * 1024)) {
      more = true;
      break;
    }
    last = query.value(0).toLongLong();
    rows << QVariantMap{{"revision", last}, {"entity", query.value(1)},
                        {"key", query.value(2)}, {"payload", decode(payload)}};
    bytes += rowBytes;
  }
  const qint64 latest = s->rows("SELECT COALESCE(MAX(revision),0) AS r FROM sync_changes").value(0).toMap()["r"].toLongLong();
  return {{"changes", rows}, {"cursor", last}, {"latest", latest}, {"more", more},
          {"deviceId", s->setting("libraryIdentity")}};
}

QString SyncManager::canonicalKey(const QString &peer, const QString &entity,
                                  const QString &key) const {
  return s
      ->rows("SELECT canonical FROM sync_aliases WHERE peer=? AND entity=? AND "
             "remote=?",
             {peer, entity, key})
      .value(0)
      .toMap()
      .value("canonical", key)
      .toString();
}
QVariantMap SyncManager::rewrite(const QString &peer, const QString &entity,
                                 QVariantMap payload) const {
  if (entity == "members") {
    payload.remove("position");
    payload["collection"] =
        canonicalKey(peer, "collections", payload["collection"].toString());
    payload["track"] =
        canonicalKey(peer, "tracks", payload["track"].toString());
  }
  if (entity == "orders") {
    payload["id"] = canonicalKey(peer, "collections", payload["id"].toString());
    QVariantList entries;
    for (const auto &v : payload["entries"].toList())
      entries << canonicalKey(peer, "members", v.toString());
    payload["entries"] = entries;
  }
  if (entity == "counters" && !payload.contains("component"))
    payload["component"] = payload["track"];
  if (entity == "likes" || entity == "lyrics" || entity == "plays" || entity == "counters")
    payload["track"] =
        canonicalKey(peer, "tracks", payload["track"].toString());
  return payload;
}
bool SyncManager::apply(const QString &entity, const QString &key,
                        const QVariant &value, QString *why) {
  auto reject = [&](const QString &message) {
    *why = message;
    return false;
  };
  const auto p = value.toMap();
  const bool remove = !value.isValid() || value.isNull();
  if (entity == "tracks") {
    if (remove) {
      s->exec("DELETE FROM sync_media_pending WHERE track=?", {key});
      return s->exec(
          "UPDATE tracks SET deleted=1,available=0,mergedInto='sync-deleted' "
          "WHERE id=?",
          {key});
    }
    bool speedOk = false, volumeOk = false;
    const double speed = p.value("speed", 1).toDouble(&speedOk),
                 volume = p.value("volumePercent", 100).toDouble(&volumeOk);
    if (!speedOk || !volumeOk || !std::isfinite(speed) || speed < .5 ||
        speed > 2 || !std::isfinite(volume) || volume < 0 || volume > 300)
      return reject("Invalid playback modifiers");
    for (const auto &field : {"audioHash", "artHash"})
      if (!p.value(field).toString().isEmpty() &&
          !validHash(p[field].toString()))
        return reject("Invalid content hash");
    auto old =
        s->rows("SELECT * FROM tracks WHERE id=?", {key}).value(0).toMap();
    const qint64 addedVal = p.value("added").toLongLong() > 0
                                ? p.value("added").toLongLong()
                                : QDateTime::currentMSecsSinceEpoch();
    if (old.isEmpty() &&
        !s->exec("INSERT INTO tracks(id,path,added,available,managed) "
                 "VALUES(?,?,?,0,1)",
                 {key, "sync://" + key, addedVal}))
      return reject(s->error());
    QStringList sets;
    QVariantList args;
    const auto hash = p.value("audioHash").toString();
    const auto blob =
        s->rows("SELECT * FROM sync_blobs WHERE hash=? AND kind='audio'",
                {hash})
            .value(0)
            .toMap();
    QFileInfo blobFile(blob["path"].toString());
    const bool ready = blobFile.isFile() &&
                       blobFile.size() == blob["size"].toLongLong() &&
                       blobFile.lastModified().toMSecsSinceEpoch() ==
                           blob["mtime"].toLongLong();
    const auto oldWire = s->rows("SELECT payload FROM sync_entities WHERE "
                                 "entity='tracks' AND key=?",
                                 {key})
                             .value(0)
                             .toMap();
    const auto oldHash = decode(oldWire["payload"].toByteArray())
                             .toMap()["audioHash"]
                             .toString();
    const auto waiting =
        s->rows("SELECT actual FROM sync_media_pending WHERE track=?", {key})
            .value(0)
            .toMap();
    const auto actual = waiting.value("actual", oldHash).toString();
    if (QFileInfo(old["path"].toString()).isFile() && hash != actual && !ready)
      s->exec("INSERT INTO sync_media_pending VALUES(?,?,?) ON CONFLICT(track) "
              "DO UPDATE SET desired=excluded.desired",
              {key, hash, actual});
    else
      s->exec("DELETE FROM sync_media_pending WHERE track=?", {key});
    for (const auto &field :
         {"title", "artist", "album", "albumArtist", "genre", "sourceUrl",
          "uploader", "videoTitle", "videoId", "sourceProvider", "sourceItemId"}) {
      const auto text = p.value(field, QString("")).toString();
      if (text.size() > 16384)
        return reject("Metadata field is too long");
      sets << QString(field) + "=?";
      args << text;
    }
    for (const auto &field : {"year", "number", "disc", "duration"}) {
      sets << QString(field) + "=?";
      args << p.value(field, 0);
    }
    sets << "speed=?" << "nightcore=?" << "volumePercent=?" << "deleted=0"
         << "mergedInto=''";
    args << speed << p.value("nightcore", false).toBool() << volume;
    if (ready && (old["path"].toString().startsWith("sync://") ||
                  old.isEmpty() || hash != actual ||
                  old["path"].toString() == blob["path"].toString())) {
      sets << "path=?" << "available=1";
      args << blob["path"];
    }
    if (validHash(p["artHash"].toString())) {
      const auto art =
          s->rows("SELECT path FROM sync_blobs WHERE hash=?", {p["artHash"]})
              .value(0)
              .toMap()["path"]
              .toString();
      if (QFileInfo::exists(art)) {
        sets << "art=?";
        args << QUrl::fromLocalFile(art).toString();
      }
    }
    args << key;
    if (!s->exec("UPDATE tracks SET " + sets.join(',') + " WHERE id=?", args)) return reject(s->error());
    return true;
  }
  if (entity == "collections") {
    if (remove)
      return s->exec("DELETE FROM collections WHERE id=?", {key});
    if (!QStringList{"playlist", "custom"}.contains(p["kind"].toString()) ||
        p["name"].toString().trimmed().isEmpty())
      return reject("Invalid collection");
    auto cover =
        s->rows("SELECT path FROM sync_blobs WHERE hash=?", {p["artHash"]})
            .value(0)
            .toMap()["path"]
            .toString();
    if (!cover.isEmpty())
      cover = QUrl::fromLocalFile(cover).toString();
    return s->exec(
        "INSERT INTO collections VALUES(?,?,?,?) ON CONFLICT(id) DO UPDATE SET "
        "name=excluded.name,kind=excluded.kind,art=CASE WHEN excluded.art<>'' "
        "THEN excluded.art ELSE collections.art END",
        {key, p["name"], p["kind"], cover.isNull() ? QString("") : cover});
  }
  if (entity == "orders") {
    if (remove)
      return true;
    if (s->rows("SELECT id FROM collections WHERE id=?", {key}).isEmpty())
      return reject("Missing collection for order");
    auto requested = p["entries"].toList();
    if (requested.size() > 100000)
      return reject("Collection order is too large");
    const auto existing = s->rows("SELECT id,position FROM members WHERE collection=? ORDER BY position,id", {key});
    QHash<QString, int> positions;
    for (const auto &value : existing) {
      const auto row = value.toMap();
      positions.insert(row["id"].toString(), row["position"].toInt());
    }
    QSet<QString> seen;
    QStringList order;
    order.reserve(requested.size());
    for (const auto &v : requested) {
      const auto id = v.toString();
      if (id.isEmpty() || seen.contains(id))
        return reject("Invalid or duplicate collection occurrence");
      seen.insert(id);
      if (positions.contains(id)) order << id;
      else if (!s->rows("SELECT id FROM members WHERE id=?", {id}).isEmpty())
        return reject("Occurrence belongs to another collection");
    }
    for (const auto &value : existing) {
      const auto id = value.toMap()["id"].toString();
      if (!seen.contains(id)) order << id;
    }
    QSqlQuery update(s->db());
    if (!update.prepare("UPDATE members SET position=? WHERE id=?"))
      return reject(update.lastError().text());
    for (int i = 0; i < order.size(); ++i) {
      if (positions.value(order[i], -1) == i) continue;
      update.bindValue(0, i);
      update.bindValue(1, order[i]);
      if (!update.exec()) return reject(update.lastError().text());
    }
    return true;
  }
  if (entity == "members") {
    if (remove)
      return s->exec("DELETE FROM members WHERE id=?", {key});
    if (s->rows("SELECT id FROM tracks WHERE id=?", {p["track"]}).isEmpty() ||
        s->rows("SELECT id FROM collections WHERE id=?", {p["collection"]})
            .isEmpty())
      return reject("Missing collection or track dependency");
    return s->exec(
        "INSERT INTO members VALUES(?,?,?,(SELECT COALESCE(MAX(position),-1)+1 "
        "FROM members WHERE collection=?)) ON CONFLICT(id) DO UPDATE SET "
        "collection=excluded.collection,track=excluded.track",
        {key, p["collection"], p["track"], p["collection"]});
  }
  if (entity == "likes") {
    if (remove)
      return s->exec("DELETE FROM likes WHERE track=?", {key});
    return s->exec("INSERT OR IGNORE INTO likes VALUES(?)",
                   {p.value("track", key)});
  }
  if (entity == "lyrics") {
    if (remove)
      return s->exec("DELETE FROM track_lyrics WHERE track=?", {key});
    const QString tid = p.value("track", key).toString();
    if (s->rows("SELECT id FROM tracks WHERE id=?", {tid}).isEmpty())
      return reject("Missing song for lyrics");
    const QString text = p.value("lyrics").toString();
    if (text.size() > 512 * 1024) return reject("Lyrics text exceeds size limit");
    const int offsetMs = std::clamp(p.value("offsetMs").toInt(), -30000, 30000);
    const int isSynced = p.value("isSynced").toBool() ? 1 : 0;
    const int picked = p.value("picked").toBool() ? 1 : 0;
    const int suppressed = p.value("suppressed").toBool() ? 1 : 0;
    const qint64 fetchedAt = p.value("fetchedAt").toLongLong();
    const qint64 updatedAt = p.value("updatedAt").toLongLong();
    const QString source = p.value("source").toString().left(64);
    // manual picks win over auto-fetched lyrics, otherwise newer updatedAt wins
    const auto existing = s->rows("SELECT picked,updatedAt FROM track_lyrics WHERE track=?", {tid}).value(0).toMap();
    if (!existing.isEmpty()) {
      const int curPicked = existing.value("picked").toBool() ? 1 : 0;
      const qint64 curUpdated = existing.value("updatedAt").toLongLong();
      if (curPicked > picked) return true;
      if (curPicked == picked && curUpdated > updatedAt) return true;
    }
    return s->exec(
        "INSERT INTO track_lyrics(track,lyrics,isSynced,source,offsetMs,picked,suppressed,fetchedAt,updatedAt) "
        "VALUES(?,?,?,?,?,?,?,?,?) ON CONFLICT(track) DO UPDATE SET "
        "lyrics=excluded.lyrics,isSynced=excluded.isSynced,source=excluded.source,"
        "offsetMs=excluded.offsetMs,picked=excluded.picked,suppressed=excluded.suppressed,"
        "fetchedAt=excluded.fetchedAt,updatedAt=excluded.updatedAt",
        {tid, text, isSynced, source, offsetMs, picked, suppressed, fetchedAt, updatedAt});
  }
  if (entity == "counters") {
    if (remove)
      return true;
    const auto ms = p["milliseconds"].toLongLong(),
               plays = p["plays"].toLongLong();
    if (ms < 0 || plays < 0 || p["device"].toString().isEmpty())
      return reject("Invalid listening counters");
    return s->exec(
        "INSERT INTO sync_counters VALUES(?,?,?,?,?,?) ON "
        "CONFLICT(device,component) DO UPDATE SET "
        "track=excluded.track,milliseconds=MAX(milliseconds,excluded."
        "milliseconds),plays=MAX(plays,excluded.plays),lastPlayed=MAX("
        "lastPlayed,excluded.lastPlayed)",
        {p["device"], p.value("component", p.value("track", QString(""))),
         p.value("track", QString("")), ms, plays, p.value("lastPlayed", 0)});
  }
  if (entity == "plays") {
    if (remove)
      return true;
    if (s->rows("SELECT id FROM tracks WHERE id=?", {p["track"]}).isEmpty())
      return reject("Missing song for listening event");
    return s->exec("INSERT OR IGNORE INTO listening_plays VALUES(?,?,?)",
                   {key, p["track"], p["playedAt"]});
  }
  return reject("Unknown sync entity");
}
QVariantMap SyncManager::beginExchange(bool scoped, const QVariantList &operations) {
  if (maintenance())
    return {{"error", "Library maintenance is in progress"}, {"retry", true}};
  if (preparing || scopedPreparing)
    return {{"error", "Preparing desktop library"}, {"retry", true}};
  if (!scoped && hasNonCounterDirty()) {
    prepare();
    return {{"error", "Preparing desktop library"}, {"retry", true}};
  }
  emit aboutToApply();
  // listening::flush may have created new local dirt, capture it before any remote merge
  for (auto value : s->rows(
           "SELECT * FROM sync_dirty WHERE entity IN ('counters','plays')")) {
    auto row = value.toMap();
    auto payload = wire(row["entity"].toString(), row["key"].toString());
    commitEntity(row["entity"].toString(), row["key"].toString(),
                 payload.isEmpty() ? QVariant() : QVariant(payload),
                 s->setting("libraryIdentity").toString());
    s->exec("DELETE FROM sync_dirty WHERE entity=? AND key=? AND generation=?",
            {row["entity"], row["key"], row["generation"]});
  }
  if (!scoped && hasNonCounterDirty()) {
    prepare();
    return {{"error", "Preparing latest library changes"}, {"retry", true}};
  }
  if (scoped && hasDirtyForOperations(operations)) {
    // prepare only the specific overlapping dirty items for this scoped push
    QVariantList scopedDirty;
    QSet<QString> seen;
    for (const auto &v : operations) {
      const auto op = v.toMap();
      const QString entity = op["entity"].toString(), key = op["key"].toString();
      if (entity == "counters" || entity == "plays" || key.isEmpty()) continue;
      const QString id = entity + ":" + key;
      if (seen.contains(id)) continue;
      seen.insert(id);
      const auto row = s->rows("SELECT * FROM sync_dirty WHERE entity=? AND key=? LIMIT 1", {entity, key}).value(0).toMap();
      if (!row.isEmpty()) scopedDirty << row;
    }
    if (!scopedDirty.isEmpty()) {
      const QVariantList items = buildPrepareItems(scopedDirty);
      QSet<QString> paths;
      for (const auto &value : items) {
        const auto item = value.toMap();
        if (!item["path"].toString().isEmpty()) paths.insert(item["path"].toString());
        const auto art = filePath(item["art"].toString());
        if (!art.isEmpty()) paths.insert(art);
      }
      QVariantMap byPath;
      for (const auto &path : paths) {
        const auto row = s->rows("SELECT * FROM sync_blobs WHERE path=? ORDER BY mtime DESC LIMIT 1", {path}).value(0);
        if (row.isValid()) byPath[path] = row;
      }
      QString err;
      const auto prepared = hashPrepareBatch(items, byPath, prepareStop);
      if (!prepared.contains("error") && !prepared.value("cancelled").toBool())
        commitPreparedResult(prepared, &err);
    }
  }
  return {};
}
QVariantMap SyncManager::exchange(const QString &peer, const QVariantList &operations, bool scoped) {
  if (operations.size() > 500) return {{"error", "Too many operations"}};
  if (exchanging || resolving) return {{"error", "Another sync request is in progress"}, {"retry", true}};
  const auto ready = beginExchange(scoped, operations);
  if (!ready.isEmpty()) return ready;
  const auto response = applyOperations(peer, operations);
  finishExchange();
  flushApplied();
  return response;
}
QVariantMap SyncManager::applyOperations(const QString &peer, const QVariantList &operations) {
  QVariantList results, aliases;
  for (auto value : operations) {
    auto op = value.toMap();
    const QString opId = op["opId"].toString(),
                  entity = op["entity"].toString(),
                  remote = op["key"].toString();
    if (opId.isEmpty() || opId.size() > 200 || remote.isEmpty() ||
        remote.size() > 200 ||
        !QStringList{"tracks", "collections", "members", "orders", "likes",
                     "lyrics", "counters", "plays"}
             .contains(entity)) {
      results << QVariantMap{
          {"opId", opId}, {"status", "error"}, {"error", "Invalid operation"}};
      continue;
    }
    const auto previous = s->rows("SELECT response FROM sync_operations WHERE "
                                  "peer=? AND operation=?",
                                  {peer, opId})
                              .value(0)
                              .toMap();
    if (!previous.isEmpty()) {
      results << decode(previous["response"].toByteArray());
      continue;
    }
    if (!s->db().transaction())
      return {{"error", "Cannot start sync transaction"}};
    s->exec("UPDATE sync_control SET applying=1 WHERE id=1");
    try {
      QString key = canonicalKey(
          peer, entity == "orders" ? QString("collections") : entity, remote);
      QVariant payload = op["payload"];
      if (payload.isValid() && !payload.isNull())
        payload = rewrite(peer, entity, payload.toMap());
      auto incoming = payload.toMap();
      auto current =
          s->rows("SELECT * FROM sync_entities WHERE entity=? AND key=?",
                  {entity, key})
              .value(0)
              .toMap();
      // independently imported identical audio shares an identity, distinct colliding UUIDs are remapped
      if (op["base"].toLongLong() == 0 && entity == "tracks" &&
          !incoming.isEmpty()) {
        const auto hash = incoming["audioHash"].toString();
        auto same =
            validHash(hash)
                ? s->rows("SELECT key FROM sync_entities WHERE entity='tracks' "
                          "AND json_extract(payload,'$.audioHash')=? AND "
                          "payload<>'null' LIMIT 1",
                          {hash})
                      .value(0)
                      .toMap()
                : QVariantMap{};
        if (!same.isEmpty())
          key = same["key"].toString();
        else if (!current.isEmpty() && decode(current["payload"].toByteArray())
                                               .toMap()
                                               .value("audioHash")
                                               .toString() != hash)
          key = uuid();
      } else if (op["base"].toLongLong() == 0 && entity == "collections" &&
                 !current.isEmpty() && !incoming.isEmpty() &&
                 decode(current["payload"].toByteArray()).toMap() != incoming)
        key = uuid();
      if (op["base"].toLongLong() == 0 && entity == "members" &&
          !current.isEmpty() && !incoming.isEmpty() &&
          decode(current["payload"].toByteArray()).toMap() != incoming)
        key = uuid();
      if (key != remote) {
        s->exec("INSERT INTO sync_aliases VALUES(?,?,?,?) ON "
                "CONFLICT(peer,entity,remote) DO UPDATE SET "
                "canonical=excluded.canonical",
                {peer, entity, remote, key});
        aliases << QVariantMap{
            {"entity", entity}, {"remote", remote}, {"canonical", key}};
        if (!incoming.isEmpty() &&
            (entity == "tracks" || entity == "collections" ||
             entity == "members")) {
          incoming["id"] = key;
          payload = incoming;
        }
        current =
            s->rows("SELECT * FROM sync_entities WHERE entity=? AND key=?",
                    {entity, key})
                .value(0)
                .toMap();
      }
      if (entity == "likes" || entity == "lyrics") {
        key = canonicalKey(peer, "tracks", remote);
        if (!incoming.isEmpty()) {
          incoming["track"] = key;
          payload = incoming;
        }
      }
      if (entity == "counters" && !incoming.isEmpty()) {
        if (incoming["device"].toString() != peer)
          throw std::runtime_error("Cannot publish another device's counters");
        key = incoming["device"].toString() + ":" +
              incoming.value("component", incoming["track"]).toString();
      }
      if (entity == "plays" && !incoming.isEmpty()) {
        key = incoming.value("session", key).toString();
      }
      current = s->rows("SELECT * FROM sync_entities WHERE entity=? AND key=?",
                        {entity, key})
                    .value(0)
                    .toMap();
      const auto revision = current["revision"].toLongLong(),
                 base = op["base"].toLongLong();
      auto currentPayload = decode(current["payload"].toByteArray());
      auto baseline = decode(s->rows("SELECT payload FROM sync_changes WHERE "
                                     "revision=? AND entity=? AND key=?",
                                     {base, entity, key})
                                 .value(0)
                                 .toMap()["payload"]
                                 .toByteArray());
      QStringList conflicts;
      bool mergedOrder = false;
      if (entity == "orders" && !incoming.isEmpty() && revision != base &&
          current["author"].toString() != peer && !baseline.toMap().isEmpty()) {
        const auto old = baseline.toMap()["entries"].toList(),
                   now = currentPayload.toMap()["entries"].toList(),
                   sent = incoming["entries"].toList();
        auto keys = [](const QVariantList &values) {
          QSet<QString> result;
          for (const auto &value : values) result.insert(value.toString());
          return result;
        };
        const auto common = keys(old).intersect(keys(now)).intersect(keys(sent));
        auto shared = [&](const QVariantList &values) {
          QVariantList result;
          for (const auto &v : values)
            if (common.contains(v.toString())) result << v;
          return result;
        };
        const auto before = shared(old), desktop = shared(now),
                   phoneOrder = shared(sent);
        const bool movedHere = desktop != before,
                   movedThere = phoneOrder != before;
        if (!(movedHere && movedThere && desktop != phoneOrder)) {
          auto p = incoming;
          QVariantList merged = movedThere ? sent : now;
          auto present = keys(merged);
          for (const auto &v : (movedThere ? now : sent))
            if (!present.contains(v.toString())) {
              merged << v;
              present.insert(v.toString());
            }
          p["entries"] = merged;
          payload = p;
          mergedOrder = true;
        }
      }
      if (!mergedOrder && entity != "counters" && entity != "plays" &&
          json(payload) != json(currentPayload)) {
        if (payload.isNull() || !payload.isValid()) {
          if (currentPayload.isValid() &&
              (entity == "tracks" || revision != base))
            conflicts << "deletion";
        } else if (revision != base && current["author"].toString() != peer) {
          auto old = baseline.toMap(), now = currentPayload.toMap(),
               merged = now, desktopChoice = now;
          for (auto it = incoming.cbegin(); it != incoming.cend(); ++it) {
            if (it.value() == old.value(it.key()))
              continue;
            if (now.value(it.key()) != old.value(it.key()) &&
                now.value(it.key()) != it.value())
              conflicts << it.key();
            else
              desktopChoice[it.key()] = it.value();
            merged[it.key()] = it.value();
          }
          payload = merged;
          if (!conflicts.isEmpty())
            currentPayload = desktopChoice;
        }
      }
      QVariantMap response{{"opId", opId}, {"entity", entity}, {"key", key}};
      if (!conflicts.isEmpty()) {
        const auto id = uuid();
        s->exec("INSERT INTO sync_conflicts VALUES(?,?,?,?,?,?,?,?,?)",
                {id, peer, opId, entity, key,
                 QString::fromUtf8(json(currentPayload)),
                 QString::fromUtf8(json(payload)), revision,
                 QString::fromUtf8(json(conflicts))});
        response.insert("status", "conflict");
        response.insert("conflict", id);
        response.insert("local", currentPayload);
        response.insert("remote", payload);
        response.insert("revision", revision);
        response.insert("fields", conflicts);
      } else {
        QString why;
        if (!apply(entity, key, payload, &why))
          throw std::runtime_error(why.toStdString());
        if (entity == "counters" || entity == "orders")
          payload = wire(entity, key);
        if (entity == "plays" && !payload.toMap().isEmpty()) {
          auto p = payload.toMap();
          p["qualified"] = true;
          payload = p;
        }
        const auto next = commitEntity(entity, key, payload, peer);
        response.insert("status", "applied");
        response.insert("revision", next);
        response.insert("payload", payload);
      }
      s->exec("INSERT INTO sync_operations VALUES(?,?,?)",
              {peer, opId, QString::fromUtf8(json(response))});
      s->exec("UPDATE sync_control SET applying=0 WHERE id=1");
      if (!s->db().commit())
        throw std::runtime_error("Could not commit sync operation");
      results << response;
    } catch (const std::exception &e) {
      s->db().rollback();
      results << QVariantMap{{"opId", opId},
                             {"status", "error"},
                             {"error", QString::fromUtf8(e.what())}};
    }
  }
  return {{"results", results}, {"aliases", aliases}};
}
void SyncManager::finishExchange() {
  // counter maxima are authoritative, replaying an operation cannot increment them twice
  s->db().transaction();
  s->exec("UPDATE sync_control SET applying=1 WHERE id=1");
  s->exec("INSERT INTO track_listens(track,plays,lastPlayed) SELECT "
          "track,SUM(plays),MAX(lastPlayed) FROM sync_counters WHERE track<>'' "
          "AND track IN (SELECT id FROM tracks) GROUP BY track HAVING 1 ON "
          "CONFLICT(track) DO UPDATE SET "
          "plays=excluded.plays,lastPlayed=excluded.lastPlayed");
  s->exec("UPDATE listening_totals SET milliseconds=(SELECT "
          "COALESCE(SUM(milliseconds),0) FROM sync_counters) WHERE id=1");
  s->exec("UPDATE sync_control SET applying=0 WHERE id=1");
  s->db().commit();
  scheduleApplied();
  emitStatus(false);
}
// each operation commits before yielding, so painting, cancellation and local actions keep working without exposing a half-written SQLite transaction
void SyncManager::exchangeAsync(QSslSocket *socket, const QString &peer,
                                const QVariantList &operations, bool scoped) {
  if (operations.size() > 500) {
    reply(socket, 400, {{"error", "Too many operations"}}); return;
  }
  if (exchanging || resolving) {
    reply(socket, 503, {{"error", "Another sync request is in progress"}, {"retry", true}}); return;
  }
  const auto ready = beginExchange(scoped, operations);
  if (!ready.isEmpty()) { reply(socket, ready.value("retry").toBool() ? 503 : 500, ready); return; }
  noteTransferActivity("Syncing library changes…", false);
  struct Batch { QVariantList operations, results, aliases; qsizetype next = 0; bool anyConflicts = false; };
  auto batch = std::make_shared<Batch>();
  batch->operations = operations;
  auto timer = new QTimer(this);
  timer->setSingleShot(true);
  QPointer<QSslSocket> connection(socket);
  exchanging = true;
  emitStatus(false);
  connect(timer, &QTimer::timeout, this, [this, timer, batch, connection, peer, scoped] {
    auto complete = [&](int code, const QVariantMap &response) {
      exchanging = false;
      timer->deleteLater();
      finishExchange();
      if (batch->anyConflicts) emit conflictsChanged();
      if (connection) reply(connection, code, response);
      if (!scoped && hasNonCounterDirty())
        QTimer::singleShot(15, this, &SyncManager::prepare);
    };
    if (closing || !connection || connection->state() == QAbstractSocket::UnconnectedState) {
      complete(503, {{"error", "Sync connection closed"}, {"retry", true}}); return;
    }
    if (maintenance()) {
      complete(503, {{"error", "Library maintenance is in progress"}, {"retry", true}}); return;
    }
    // ignore listening counter/play flushes mid-batch so active playback never aborts sync
    if (!scoped && hasNonCounterDirty()) {
      complete(503, {{"error", "Desktop library changed during sync"}, {"retry", true}}); return;
    }
    QElapsedTimer slice; slice.start();
    int processed = 0;
    while (batch->next < batch->operations.size()) {
      const auto response = applyOperations(peer, {batch->operations[batch->next++]});
      if (response.contains("error")) { complete(500, response); return; }
      const auto resList = response.value("results").toList();
      for (const auto &rv : resList)
        if (rv.toMap().value("status").toString() == "conflict") batch->anyConflicts = true;
      batch->results += resList;
      batch->aliases += response.value("aliases").toList();
      if (++processed >= 8 || slice.elapsed() >= 5) break;
    }
    if (batch->next == batch->operations.size())
      complete(200, {{"results", batch->results}, {"aliases", batch->aliases}});
    else timer->start(0);
  });
  timer->start(0);
}
QVariantMap SyncManager::resolveConflict(const QString &id, bool usePhone,
    qint64 expectedRevision, const QString &expectedPhone, const QString &peer, bool tracksOnly) {
  auto outcome = [&](const QString &status, const QString &text = QString()) {
    return QVariantMap{{"id", id}, {"status", status}, {"message", text}};
  };
  const auto c = s->rows("SELECT * FROM sync_conflicts WHERE id=?", {id}).value(0).toMap();
  if (c.isEmpty()) return outcome("missing", "Choice was already resolved");
  if ((!peer.isEmpty() && c["peer"].toString() != peer) ||
      (tracksOnly && c["entity"].toString() != "tracks"))
    return outcome("skipped", "Only the selected phone's song choices are included");
  if (!s->rows("SELECT key FROM sync_dirty WHERE entity=? AND key=? LIMIT 1", {c["entity"], c["key"]}).isEmpty())
    return outcome("stale", "Library changed; review this choice again");
  const auto latest = s->rows("SELECT revision,payload FROM sync_entities WHERE entity=? AND key=?",
                              {c["entity"], c["key"]}).value(0).toMap();
  if (latest["revision"] != c["revision"] ||
      (expectedRevision >= 0 && expectedRevision != c["revision"].toLongLong()) ||
      (!expectedPhone.isEmpty() && expectedPhone != c["remote"].toString())) {
    s->exec("UPDATE sync_conflicts SET local=?,revision=? WHERE id=?",
            {latest["payload"], latest["revision"], id});
    return outcome("stale", "Library changed; review this choice again");
  }
  if (!s->db().transaction()) return outcome("error", "Cannot begin the library update");
  try {
    QString why;
    const auto payload = decode(c[usePhone ? "remote" : "local"].toByteArray());
    if (!s->exec("UPDATE sync_control SET applying=1 WHERE id=1") ||
        !apply(c["entity"].toString(), c["key"].toString(), payload, &why))
      throw std::runtime_error(why.isEmpty() ? "Cannot apply the library choice" : why.toStdString());
    commitEntity(c["entity"].toString(), c["key"].toString(), payload,
                 usePhone ? c["peer"].toString() : s->setting("libraryIdentity").toString(), true);
    if (!s->exec("DELETE FROM sync_conflicts WHERE id=?", {id}) ||
        !s->exec("UPDATE sync_control SET applying=0 WHERE id=1") || !s->db().commit())
      throw std::runtime_error("Cannot commit the library choice");
    return outcome("resolved");
  } catch (const std::exception &error) {
    s->db().rollback();
    return outcome("error", QString::fromUtf8(error.what()));
  }
}

void SyncManager::resolve(const QString &id, bool usePhone, qint64 expectedRevision, const QString &expectedPhone) {
  if (maintenance() || exchanging || resolving) { emit error("Wait for the current task to finish"); return; }
  if (preparing || scopedPreparing || hasNonCounterDirty()) {
    prepare(); emit error("Preparing the latest library changes; review this choice again shortly"); return;
  }
  emit aboutToApply();
  const auto result = resolveConflict(id, usePhone, expectedRevision, expectedPhone);
  if (result["status"] == "resolved") emit applied();
  else if (result["status"] != "missing") emit error(result["message"].toString());
  emit conflictsChanged();
  emitStatus(true);
}

void SyncManager::resolveMany(const QVariantList &snapshots, bool usePhone) {
  if (snapshots.isEmpty()) return;
  if (maintenance() || preparing || scopedPreparing || exchanging || resolving) { emit error("Wait for the current task to finish"); return; }
  if (hasNonCounterDirty()) {
    prepare(); emit error("Preparing the latest library changes; review these choices again shortly"); return;
  }
  const auto peer = snapshots.first().toMap()["peer"].toString();
  if (peer.isEmpty()) { emit error("Select song choices for one paired phone"); return; }
  startResolutions(snapshots, usePhone, peer);
}

void SyncManager::cancelResolutions() { resolutionCancelled = true; }

void SyncManager::startResolutions(const QVariantList &snapshots, bool usePhone,
                                   const QString &peer, QSslSocket *socket) {
  struct Batch { QVariantList rows, results; qsizetype next = 0; int resolved = 0, skipped = 0, failed = 0; QSet<QString> ids; QElapsedTimer progress; };
  auto batch = std::make_shared<Batch>();
  batch->rows = snapshots;
  batch->progress.start();
  QPointer<QSslSocket> connection(socket);
  const bool remote = socket != nullptr;
  auto timer = new QTimer(this);
  timer->setSingleShot(true);
  resolving = true; resolutionCancelled = false;
  progressValue = snapshots.isEmpty() ? 1.0 : 0.0;
  resolutionResult = {{"resolved", 0}, {"skipped", 0}, {"failed", 0}, {"total", snapshots.size()}, {"cancelled", false}, {"message", "Applying song choices"}};
  message = "Applying song choices";
  emit aboutToApply();
  emit resolutionProgressChanged();
  emitStatus(true);
  connect(timer, &QTimer::timeout, this, [this, timer, batch, connection, peer, remote, usePhone] {
    const bool interrupted = closing || resolutionCancelled || maintenance() ||
        (remote && (!connection || connection->state() == QAbstractSocket::UnconnectedState));
    QElapsedTimer slice; slice.start();
    int processed = 0;
    if (!interrupted) while (batch->next < batch->rows.size()) {
      const auto row = batch->rows[batch->next++].toMap();
      const auto id = row["id"].toString();
      const auto phone = row.contains("phoneVersion") ? row["phoneVersion"].toString() : row["remote"].toString();
      QVariantMap result;
      if (id.isEmpty() || !row.contains("revision") || row["revision"].toLongLong() < 0 || phone.isEmpty() || batch->ids.contains(id))
        result = {{"id", id}, {"status", "skipped"}, {"message", "Missing or duplicate review baseline"}};
      else { batch->ids.insert(id); result = resolveConflict(id, usePhone, row["revision"].toLongLong(), phone, peer, true); }
      const auto status = result["status"].toString();
      if (status == "resolved") ++batch->resolved;
      else if (status == "error") ++batch->failed;
      else ++batch->skipped;
      batch->results << result;
      if (++processed >= 8 || slice.elapsed() >= 5) break;
    }
    const bool finished = interrupted || batch->next == batch->rows.size();
    resolutionResult = {{"resolved", batch->resolved}, {"skipped", batch->skipped}, {"failed", batch->failed},
        {"total", batch->rows.size()}, {"cancelled", interrupted},
        {"message", QString("%1 song choices applied · %2 skipped · %3 failed%4").arg(batch->resolved).arg(batch->skipped).arg(batch->failed).arg(interrupted ? " · remaining choices kept" : "")}};
    message = finished ? resolutionResult["message"].toString() : QString("Applying song choices · %1/%2").arg(batch->next).arg(batch->rows.size());
    if (finished) {
      resolving = false;
      progressValue = -1;
      timer->deleteLater();
      if (batch->resolved) emit applied();
      emit conflictsChanged();
      emit resolutionProgressChanged();
      emitStatus(true);
      if (connection) reply(connection, 200, {{"results", batch->results}, {"summary", resolutionResult}});
      if (hasNonCounterDirty()) QTimer::singleShot(15, this, &SyncManager::prepare);
    } else {
      progressValue = batch->rows.isEmpty() ? 1.0 : qBound(0.0, double(batch->next) / double(batch->rows.size()), 1.0);
      if (batch->progress.elapsed() >= 150) {
        batch->progress.restart(); emit resolutionProgressChanged(); emitStatus(false);
      }
      timer->start(0);
    }
  });
  timer->start(0);
}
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

static QString findAdbExecutable() {
  const QString fromPath = QStandardPaths::findExecutable("adb");
  if (!fromPath.isEmpty()) return fromPath;
#ifdef Q_OS_WIN
  const QString bin = QStringLiteral("adb.exe");
#else
  const QString bin = QStringLiteral("adb");
#endif
  QStringList candidates;
  const QString appDir = QCoreApplication::applicationDirPath();
  candidates << appDir + "/" + bin << appDir + "/platform-tools/" + bin;
  for (const char *env : {"ANDROID_HOME", "ANDROID_SDK_ROOT"}) {
    const QString root = qEnvironmentVariable(env).trimmed();
    if (!root.isEmpty()) candidates << root + "/platform-tools/" + bin;
  }
  const QString home = QDir::homePath();
#ifdef Q_OS_WIN
  const QString localAppData = qEnvironmentVariable("LOCALAPPDATA").trimmed();
  if (!localAppData.isEmpty()) candidates << localAppData + "/Android/Sdk/platform-tools/" + bin;
  candidates << home + "/AppData/Local/Android/Sdk/platform-tools/" + bin
             << home + "/platform-tools/" + bin
             << home + "/scoop/shims/" + bin
             << QStringLiteral("C:/platform-tools/adb.exe")
             << QStringLiteral("C:/Android/platform-tools/adb.exe")
             << QStringLiteral("C:/Android/Sdk/platform-tools/adb.exe");
  const QString programData = qEnvironmentVariable("ProgramData").trimmed();
  if (!programData.isEmpty()) candidates << programData + "/chocolatey/bin/" + bin;
#else
  candidates << home + "/Android/Sdk/platform-tools/" + bin
             << home + "/platform-tools/" + bin
             << QStringLiteral("/usr/bin/adb")
             << QStringLiteral("/usr/local/bin/adb")
             << QStringLiteral("/opt/android-sdk/platform-tools/adb")
             << QStringLiteral("/usr/lib/android-sdk/platform-tools/adb");
#endif
  for (const QString &candidate : candidates) {
    const QFileInfo fi(candidate);
#ifdef Q_OS_WIN
    if (fi.exists() && fi.isFile()) return fi.absoluteFilePath();
#else
    if (fi.exists() && fi.isFile() && fi.isExecutable()) return fi.absoluteFilePath();
#endif
  }
  return {};
}

static bool runAdbCommand(const QString &adbPath, const QStringList &args, int timeoutMs,
                          QString *stdoutOut, QString *stderrOut, bool *timedOut = nullptr) {
  QProcess proc;
#ifdef Q_OS_WIN
  // hide the cmd flash without a kill-on-close job object so we dont spawn the adb daemon and immediately murder it
  proc.setCreateProcessArgumentsModifier([](QProcess::CreateProcessArguments *a) {
    a->flags |= CREATE_NO_WINDOW;
  });
#endif
  proc.start(adbPath, args);
  if (!proc.waitForStarted(2000)) {
    if (stderrOut) *stderrOut = proc.errorString();
    return false;
  }
  if (!proc.waitForFinished(timeoutMs)) {
    proc.kill();
    proc.waitForFinished(500);
    if (timedOut) *timedOut = true;
    return false;
  }
  if (stdoutOut) *stdoutOut = QString::fromUtf8(proc.readAllStandardOutput());
  if (stderrOut) *stderrOut = QString::fromUtf8(proc.readAllStandardError()).trimmed();
  return proc.exitStatus() == QProcess::NormalExit && proc.exitCode() == 0;
}

QVariantMap SyncManager::parseAdbDevices(const QString &output) {
  QStringList ready;
  int unauthorized = 0, offline = 0, noPermissions = 0;
  bool seenHeader = false;
  const QStringList lines = output.split('\n');
  for (const QString &raw : lines) {
    const QString line = raw.trimmed();
    if (line.isEmpty() || line.startsWith('*')) continue;
    if (line.startsWith(QLatin1String("List of devices"), Qt::CaseInsensitive)) {
      seenHeader = true;
      continue;
    }
    if (!seenHeader) continue;
    const QStringList parts = line.split(QRegularExpression("\\s+"), Qt::SkipEmptyParts);
    if (parts.size() < 2) continue;
    const QString &serial = parts[0];
    const QString &state = parts[1];
    if (state == QLatin1String("device")) ready << serial;
    else if (state == QLatin1String("unauthorized")) ++unauthorized;
    else if (state == QLatin1String("offline")) ++offline;
    else if (state == QLatin1String("no")) ++noPermissions;
  }
  return {{"ready", ready}, {"unauthorized", unauthorized}, {"offline", offline}, {"noPermissions", noPermissions}};
}

QVariantMap SyncManager::enableUsbSync() {
  if (!server.isListening()) setEnabled(true);
  if (!server.isListening()) return {{"ok", false}, {"message", "Could not start desktop sync server"}};
  refreshAddresses();
  const quint16 activePort = server.serverPort() ? server.serverPort() : listenPort;
  const QString adbPath = findAdbExecutable();
  if (adbPath.isEmpty())
    return {{"ok", false},
            {"message", "adb not found — install Android Platform Tools for USB debugging sync, or turn on USB tethering on your phone"}};
  QString devicesOut, devicesErr;
  bool devicesTimeout = false;
  if (!runAdbCommand(adbPath, {"devices"}, 8000, &devicesOut, &devicesErr, &devicesTimeout)) {
    if (devicesTimeout) return {{"ok", false}, {"message", "adb timed out while checking USB devices"}};
    return {{"ok", false}, {"message", devicesErr.isEmpty() ? "Could not query USB devices via adb" : devicesErr}};
  }
  const QVariantMap parsed = parseAdbDevices(devicesOut);
  const QStringList ready = parsed.value("ready").toStringList();
  const int unauthorized = parsed.value("unauthorized").toInt();
  const int offline = parsed.value("offline").toInt();
  const int noPermissions = parsed.value("noPermissions").toInt();
  if (ready.isEmpty()) {
    if (unauthorized > 0)
      return {{"ok", false}, {"message", "Phone connected, but USB debugging isn't allowed yet — unlock your phone and tap Allow"}};
    if (noPermissions > 0)
      return {{"ok", false}, {"message", "USB phone detected without permission — install android-udev rules or reconnect the cable"}};
    if (offline > 0)
      return {{"ok", false}, {"message", "Phone appears offline over USB — unplug and replug the cable, then try again"}};
    return {{"ok", false}, {"message", "No Android phone detected over USB — enable USB debugging on your phone or use USB tethering"}};
  }
  const QString portSpec = QString("tcp:%1").arg(activePort);
  int okCount = 0;
  QString lastErr;
  // reverse per serial so having an emulator or second phone plugged in never blows up with more-than-one-device
  for (const QString &serial : ready) {
    QString revOut, revErr;
    bool revTimeout = false;
    if (runAdbCommand(adbPath, {"-s", serial, "reverse", portSpec, portSpec}, 5000, &revOut, &revErr, &revTimeout)) {
      ++okCount;
    } else if (revTimeout) {
      lastErr = "adb reverse timed out";
    } else if (!revErr.isEmpty()) {
      lastErr = revErr;
    }
  }
  if (okCount == 0)
    return {{"ok", false}, {"message", lastErr.isEmpty() ? "Could not create USB sync tunnel" : lastErr}};
  if (okCount > 1)
    return {{"ok", true}, {"message", QString("USB sync ready on %1 devices (port %2) — tap Sync on your phone").arg(okCount).arg(activePort)}};
  if (unauthorized > 0)
    return {{"ok", true}, {"message", QString("USB sync ready (port %1) — tap Sync on your phone (another USB device still needs Allow USB Debugging)").arg(activePort)}};
  return {{"ok", true}, {"message", QString("USB sync ready (port %1) — tap Sync on your phone").arg(activePort)}};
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
  // reap idle connections without cutting off long active transfers
  auto timeout = new QTimer(socket);
  timeout->setObjectName("idleTimeout");
  timeout->setSingleShot(true);
  timeout->start(45000);
  connect(timeout, &QTimer::timeout, socket, [socket] { socket->abort(); });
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
  if (timeout)
    timeout->start(45000);
  auto buffer = socket->property("request").toByteArray();
  socket->setProperty("request", QVariant());
  if (socket->bytesAvailable() > 0)
    buffer.append(socket->readAll());
  if (buffer.isEmpty())
    return;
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
  const qsizetype totalSize = end + 4 + length;
  if (buffer.size() < totalSize) {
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
                      : code == 429             ? "Too Many Requests"
                      : code == 415             ? "Unsupported Media Type"
                      : code == 413             ? "Payload Too Large"
                      : code == 401             ? "Unauthorized"
                      : code == 404             ? "Not Found"
                      : code == 409             ? "Conflict"
                                                : "Bad Request";
  const QByteArray connectionHeader =
      keep ? "Connection: keep-alive\r\nKeep-Alive: timeout=60, max=4000\r\n"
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
      (keep ? "Connection: keep-alive\r\nKeep-Alive: timeout=60, max=4000\r\n\r\n" : "Connection: close\r\n\r\n");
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
        const auto lv = left.value(field), rv = right.value(field);
        bool lvNum = false, rvNum = false;
        const double ln = lv.toDouble(&lvNum), rn = rv.toDouble(&rvNum);
        const bool numeric = (lv.typeId() == QMetaType::Double || lv.typeId() == QMetaType::Int || lv.typeId() == QMetaType::LongLong ||
                              rv.typeId() == QMetaType::Double || rv.typeId() == QMetaType::Int || rv.typeId() == QMetaType::LongLong) &&
                             lv.typeId() != QMetaType::Bool && rv.typeId() != QMetaType::Bool && lvNum && rvNum;
        if (numeric ? std::fabs(ln - rn) > 1e-6 : lv != rv) changedFields<<field;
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
    if (method == "GET") {
      reply(socket, 200, {
          {"eqPresets", s->setting("eqCustomPresets", QVariantList{}).toList()},
          {"eqState", currentEqState()},
      });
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
      reply(socket, 200, {{"eqPresets", merged}, {"eqState", mergedState}});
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
        const auto match = QRegularExpression("^bytes=(\\d+)-$").match(range);
        if (!match.hasMatch()) {
          reply(socket, 400, {{"error", "Invalid range"}});
          return;
        }
        offset = match.captured(1).toLongLong();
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
      const QString uploadKey = peer + ":" + hash;
      if (activeUploads.contains(uploadKey) || activeBlobWrites >= 8) {
        reply(socket, 503, {{"error", "Desktop upload is busy"}, {"retry", true}});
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
      watcher->setFuture(QtConcurrent::run(&syncPool, [stagePath, offset, body] {
        QFile file(stagePath);
        if (!file.open(QIODevice::ReadWrite))
          return QVariantMap{{"error", "Cannot stage incoming content"}};
        if (offset != file.size())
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
    reply(socket, 400,
          {{"error", "Content is not referenced by the shared library"}});
    return;
  }
  const auto payload = decode(reference["payload"].toByteArray()).toMap();
  const bool audio = payload["audioHash"] == hash;
  QString target;
  if (audio) {
    const auto current =
        s->rows("SELECT path FROM tracks WHERE id=?", {reference["key"]})
            .value(0)
            .toMap()["path"]
            .toString();
    if (QFileInfo(current).isFile())
      target = current;
    else {
      auto dir = s->setting("musicDir", QDir::homePath() + "/Music/SillyPlayer")
                     .toString() +
                 "/Synced";
      QDir().mkpath(dir);
      auto extension =
          QFileInfo(payload["fileName"].toString()).suffix().toLower();
      if (!QRegularExpression("^[a-z0-9]{1,10}$").match(extension).hasMatch())
        extension = "mp3";
      target = dir + "/" + hash + "." + extension;
    }
  } else {
    QDir().mkpath(stateDir + "/art");
    target = stateDir + "/art/" + hash + ".img";
  }
  auto watcher = new QFutureWatcher<QVariantMap>(this);
  QPointer<QSslSocket> connection(socket);
  connect(
      watcher, &QFutureWatcher<QVariantMap>::finished, this,
      [this, watcher, connection, uploadKey, hash, target, audio] {
        activeUploads.remove(uploadKey);
        auto result = watcher->result();
        watcher->deleteLater();
        if (result.contains("error")) {
          if (connection)
            reply(connection, 400, result);
          return;
        }
        const qint64 size = result["size"].toLongLong();
        const qint64 mtime = result["mtime"].toLongLong();
        const QString fileId = result["identity"].toString();
        s->db().transaction();
        s->exec("INSERT INTO sync_blobs VALUES(?,?,?,?,?) ON CONFLICT(hash) DO "
                "UPDATE SET "
                "path=excluded.path,size=excluded.size,mtime=excluded.mtime",
                {hash, target, size, mtime, audio ? "audio" : "art"});
        s->exec("UPDATE sync_control SET applying=1 WHERE id=1");
        const auto rows =
            s->rows("SELECT entity,key,payload FROM sync_entities WHERE entity='tracks' AND payload<>'null' AND json_extract(payload,'$.audioHash')=? "
                    "UNION "
                    "SELECT entity,key,payload FROM sync_entities WHERE payload<>'null' AND json_extract(payload,'$.artHash')=?",
                    {hash, hash});
        QString why;
        for (auto v : rows) {
          auto r = v.toMap();
          auto p = decode(r["payload"].toByteArray()).toMap();
          if (audio && r["entity"] == "tracks")
            s->exec("UPDATE tracks SET path=?,size=?,mtime=?,identity=?,available=1,deleted=0,managed=1 WHERE id=?",
                    {target, size, mtime, fileId, r["key"]});
          apply(r["entity"].toString(), r["key"].toString(), p, &why);
        }
        s->exec("UPDATE sync_control SET applying=0 WHERE id=1");
        s->db().commit();
        if (connection)
          reply(connection, 200,
                {{"complete", true}, {"hash", hash}, {"offset", size}});
        // coalesce UI library refreshes across multi-file transfers instead of rebuilding models per file
        noteTransferActivity({}, true);
        scheduleApplied();
      });
  watcher->setFuture(QtConcurrent::run(&syncPool, [file, target, hash] {
    try {
      if (hashFile(file) != hash) {
        QFile::remove(file);
        throw std::runtime_error(
            "Content checksum mismatch; retry the transfer");
      }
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
QVariantList SyncManager::mergeEqPresets(const QVariantList &local, const QVariantList &remote) {
  QMap<QString, QVariantMap> byId;
  QStringList idOrder;
  auto ingest = [&](const QVariantList &source) {
    for (const auto &v : source) {
      const auto raw = v.toMap();
      const QString id = raw.value("id").toString().trimmed();
      if (id.isEmpty()) continue;
      const QString name = raw.value("name").toString().trimmed();
      const bool deleted = raw.value("deleted").toBool();
      if (!deleted && name.isEmpty()) continue;
      const qint64 updatedAt = raw.value("updatedAt").toLongLong();
      const auto rawGains = raw.value("gains").toList();
      QVariantList gains;
      gains.reserve(10);
      for (int i = 0; i < 10; ++i) {
        const double g = i < rawGains.size() ? rawGains[i].toDouble() : 0.0;
        gains << (std::isfinite(g) ? std::clamp(g, -12.0, 12.0) : 0.0);
      }
      QVariantMap item{{"id", id}, {"name", name}, {"gains", gains}, {"updatedAt", updatedAt}, {"deleted", deleted}};
      if (!byId.contains(id)) idOrder << id;
      const auto prev = byId.value(id);
      const qint64 prevAt = prev.value("updatedAt").toLongLong();
      if (!byId.contains(id) || updatedAt > prevAt || (updatedAt == prevAt && prev.value("deleted").toBool() && !deleted)) {
        byId.insert(id, item);
      }
    }
  };
  ingest(local);
  ingest(remote);
  QMap<QString, QVariantMap> activeByName;
  QVariantList tombstones;
  for (const auto &id : idOrder) {
    const auto item = byId.value(id);
    if (item.value("deleted").toBool()) {
      tombstones << item;
      continue;
    }
    const QString key = item.value("name").toString().toLower();
    if (!activeByName.contains(key) || item.value("updatedAt").toLongLong() > activeByName.value(key).value("updatedAt").toLongLong()) {
      activeByName.insert(key, item);
    }
  }
  QVariantList active;
  active.reserve(activeByName.size());
  for (auto it = activeByName.cbegin(); it != activeByName.cend(); ++it) active << it.value();
  std::sort(active.begin(), active.end(), [](const QVariant &a, const QVariant &b) {
    return a.toMap().value("name").toString().compare(b.toMap().value("name").toString(), Qt::CaseInsensitive) < 0;
  });
  QVariantList merged = tombstones;
  merged.append(active);
  return merged;
}
QVariantMap SyncManager::mergeEqState(const QVariantMap &local, const QVariantMap &remote,
                                      const QVariantList &mergedPresets) {
  auto normalize = [](const QVariantMap &raw) -> QVariantMap {
    const auto rawGains = raw.value("gains").toList();
    QVariantList gains;
    gains.reserve(10);
    for (int i = 0; i < 10; ++i) {
      const double g = i < rawGains.size() ? rawGains[i].toDouble() : 0.0;
      gains << (std::isfinite(g) ? std::clamp(g, -12.0, 12.0) : 0.0);
    }
    const QString preset = raw.value("preset").toString().trimmed();
    return {
        {"enabled", raw.value("enabled").toBool()},
        {"preset", preset.isEmpty() ? QStringLiteral("Flat") : preset},
        {"gains", gains},
        {"updatedAt", qMax<qint64>(0, raw.value("updatedAt").toLongLong())},
    };
  };
  const auto l = normalize(local);
  QVariantMap win = l;
  if (!remote.isEmpty()) {
    const auto r = normalize(remote);
    if (r.value("updatedAt").toLongLong() > l.value("updatedAt").toLongLong()) win = r;
  }
  // if the selected custom preset got updated or deleted remotely keep the live eq config in sync with it
  const QString activeName = win.value("preset").toString();
  static const QStringList builtins{"Flat", "Bass Boost", "Rock", "Pop", "Classical", "Custom"};
  bool isBuiltin = false;
  for (const auto &b : builtins) {
    if (activeName.compare(b, Qt::CaseInsensitive) == 0) {
      isBuiltin = true;
      break;
    }
  }
  if (!isBuiltin) {
    bool foundActive = false;
    qint64 deletedAt = -1;
    for (const auto &v : mergedPresets) {
      const auto p = v.toMap();
      if (p.value("name").toString().compare(activeName, Qt::CaseInsensitive) != 0) continue;
      if (!p.value("deleted").toBool()) {
        foundActive = true;
        if (p.value("updatedAt").toLongLong() > win.value("updatedAt").toLongLong()) {
          win["gains"] = p.value("gains").toList();
          win["preset"] = p.value("name").toString();
        }
        break;
      } else {
        deletedAt = qMax(deletedAt, p.value("updatedAt").toLongLong());
      }
    }
    if (!foundActive && deletedAt >= 0) win["preset"] = QStringLiteral("Custom");
  }
  return win;
}
void SyncManager::resetLocalState() {
  resolutionResult.clear();
  lastSeenWritten.clear();
  emit resolutionProgressChanged();
  emit conflictsChanged();
  emit devicesChanged();
  emitStatus(true);
}
// both sides already have SHA-256 of the pairing credential, never broadcast an identity
QByteArray SyncManager::discoveryReplyPayload(const QByteArray &probe, const QByteArray &key,
                                              quint16 port, qint64 now) {
  if (probe.size() != 60 || !probe.startsWith("SP2?") || key.size() != 32) return {};
  const auto stamp = qFromBigEndian<qint64>(probe.constData() + 4);
  if (stamp < now - 120 || stamp > now + 120) return {};
  const auto mac = QMessageAuthenticationCode::hash(probe.first(28), key, QCryptographicHash::Sha256);
  if (CRYPTO_memcmp(mac.constData(), probe.constData() + 28, 32)) return {};
  QByteArray reply("SP2!");
  reply.append(char(port >> 8)).append(char(port & 255));
  return reply + QMessageAuthenticationCode::hash(reply + probe, key, QCryptographicHash::Sha256);
}

QString SyncManager::matchPeerToken(const QByteArray &digest) const {
  if (digest.size() != 32) return {};
  QString matched;
  // compare every paired SHA-256 key in constant time to avoid timing leaks
  for (auto it = pairedKeys.cbegin(); it != pairedKeys.cend(); ++it) {
    if (it.key().size() == 32 && CRYPTO_memcmp(it.key().constData(), digest.constData(), 32) == 0)
      matched = it.value();
  }
  return matched;
}

void SyncManager::refreshPairedKeys() {
  pairedKeys.clear();
  if (!enabled()) return;
  for (const auto &row : s->rows("SELECT id,token FROM sync_peers")) {
    const auto peer = row.toMap();
    const auto key = QByteArray::fromHex(peer["token"].toByteArray());
    if (key.size() == 32) pairedKeys.insert(key, peer["id"].toString());
  }
}

void SyncManager::setDiscoveryEnabled(bool value) {
  discoveryAllowed = value;
  if (enabled() && value) startDiscovery();
  else stopDiscovery();
  s->setSetting("syncDiscovery", discoveryAllowed);
  emitStatus(true);
}

void SyncManager::startDiscovery() {
  if (discovery.state() == QAbstractSocket::BoundState) return;
  if (!discovery.bind(QHostAddress::AnyIPv4, listenPort ? kDiscoveryPort : 0)) {
    discoveryAllowed = false;
    s->setSetting("syncDiscovery", false);
    emit error(discovery.errorString());
    return;
  }
}

void SyncManager::stopDiscovery() {
  discovery.close();
}

void SyncManager::handleDiscoveryDatagram() {
  while (discovery.hasPendingDatagrams()) {
    QHostAddress sender;
    quint16 senderPort;
    QByteArray probe(61, 0);
    const auto n = discovery.readDatagram(probe.data(), probe.size(), &sender, &senderPort);
    if (n != 60 || !discoveryAllowed || !enabled() || (!sender.isLoopback() && !privateAddress(sender))) continue;
    probe.resize(n);
    if (recentProbes.contains(probe)) continue;
    const auto now = QDateTime::currentSecsSinceEpoch();
    for (auto it = pairedKeys.cbegin(); it != pairedKeys.cend(); ++it) {
      const auto reply = discoveryReplyPayload(probe, it.key(), server.serverPort(), now);
      if (reply.isEmpty()) continue;
      recentProbes.removeIf([now](auto it) { return it.value() < now; });
      if (recentProbes.size() >= 256) break;
      if (!sender.isLoopback()) refreshAddresses();
      if (localPeer(sender)) {
        recentProbes.insert(probe, now + 240);
        discovery.writeDatagram(reply, sender, senderPort);
      }
      break;
    }
  }
}
void SyncManager::shutdown() {
  if (closing)
    return;
  closing = true;
  prepareStop->store(true);
  stopDiscovery();
  closeListeners();
  debounce.stop();
  expiry.stop();
  appliedTimer.stop();
  transferIdleTimer.stop();
  addressRefreshTimer.stop();
  for (auto socket : QSet<QSslSocket *>(sockets))
    socket->abort();
  worker.waitForFinished();
  for (auto child : findChildren<QFutureWatcher<QVariantMap> *>())
    child->waitForFinished();
  for (auto child : findChildren<QFutureWatcher<QVariantList> *>())
    child->waitForFinished();
  syncPool.waitForDone();
}
