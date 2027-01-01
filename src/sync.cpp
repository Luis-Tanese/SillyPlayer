#include "sync.h"
#include "sync_internal.h"
#include "contenthash.h"
#include "platformfiles.h"
#include "third_party/qrcodegen.hpp"
#include <QClipboard>
#include <QCoreApplication>
#include <QCryptographicHash>
#include <QDateTime>
#include <QDir>
#include <QDirIterator>
#include <QElapsedTimer>
#include <QFileDialog>
#include <QFileInfo>
#include <QGuiApplication>
#include <QHostInfo>
#include <QJsonArray>
#include <QJsonDocument>
#include <QJsonObject>
#include <QMessageAuthenticationCode>
#include <QNetworkInformation>
#include <QNetworkInterface>
#include <QProcess>
#include <QRandomGenerator>
#include <QRegularExpression>
#include <QSaveFile>
#include <QSqlError>
#include <QSqlQuery>
#include <QSslCertificate>
#include <QSslCipher>
#include <QSslKey>
#include <QSslSocket>
#include <QStandardPaths>
#include <QThread>
#include <QThreadPool>
#include <QUrl>
#include <QUrlQuery>
#include <QUuid>
#include <QtConcurrent>
#include <QtEndian>
#ifdef Q_OS_WIN
#include <windows.h>
#endif
#include <algorithm>
#include <cmath>
#include <cstring>
#include <memory>
#include <openssl/crypto.h>
#include <openssl/ec.h>
#include <openssl/evp.h>
#include <openssl/pem.h>
#include <openssl/x509.h>
#include <stdexcept>

namespace SyncInternal {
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
  return QRegularExpression("^[a-f0-9]{64}\\z").match(hash).hasMatch();
}
bool syncValuesEqual(const QVariant &a, const QVariant &b) {
  auto isNumeric = [](const QVariant &v) {
    const int t = v.typeId();
    return t == QMetaType::Double || t == QMetaType::Float ||
           t == QMetaType::Int || t == QMetaType::UInt ||
           t == QMetaType::LongLong || t == QMetaType::ULongLong;
  };
  if (a.typeId() != QMetaType::Bool && b.typeId() != QMetaType::Bool &&
      isNumeric(a) && isNumeric(b)) {
    bool aOk = false, bOk = false;
    const double an = a.toDouble(&aOk), bn = b.toDouble(&bOk);
    if (aOk && bOk)
      return std::fabs(an - bn) <= 1e-6;
  }
  return a == b;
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
        if (!cached.isEmpty() && !cached["hash"].toString().isEmpty() &&
            cached["size"].toLongLong() == fi.size() &&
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
          // keep sync_dirty intact later if an existing file failed to hash transiently
          if (!path.isEmpty() && pendingHashes.contains(path))
            item["hashFailed"] = true;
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
} // namespace SyncInternal
using namespace SyncInternal;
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
  blacklistSyncAllowed = s->setting("syncShuffleBlacklist", false).toBool();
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
    int committed = 0, deferred = 0;
    const bool ok = commitPreparedResult(result, &err, &committed, &deferred);
    const qint64 remaining = ok ? s->rows("SELECT COUNT(*) AS n FROM sync_dirty").value(0).toMap()["n"].toLongLong() : 0;
    // stop looping if a batch only hit unreadable files so prepare does not spin every 15ms
    const bool more = ok && remaining > 0 && (deferred == 0 || (committed > 0 && remaining > deferred)) && enabled();
    preparing = more;
    if (more) {
      if (prepareTotal < remaining) prepareTotal = remaining;
      const qint64 done = qMax<qint64>(0, prepareTotal - remaining);
      progressValue = prepareTotal > 0 ? qBound(0.0, double(done) / double(prepareTotal), 1.0) : -1;
      message = QString("Preparing library for sync (%1/%2)").arg(done).arg(prepareTotal);
    } else {
      prepareTotal = 0;
      progressValue = -1;
      if (!ok)
        message = err.isEmpty() ? QStringLiteral("Could not save sync journal") : err;
      else if (deferred > 0)
        message = QString("Ready to sync (%1 %2 unreadable, will retry)")
                      .arg(deferred)
                      .arg(deferred == 1 ? QStringLiteral("file") : QStringLiteral("files"));
      else
        message = "Ready to sync";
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
bool SyncManager::commitPreparedResult(const QVariantMap &result, QString *errorOut,
                                       int *committedOut, int *deferredOut) {
  if (!s->db().transaction()) {
    if (errorOut) *errorOut = "Cannot update sync journal";
    return false;
  }
  bool ok = true;
  int committed = 0, deferred = 0;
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
      } else {
        // first-time scoped prep (generation 0) must not clobber or clear a concurrent local edit
        if (!s->rows("SELECT 1 FROM sync_dirty WHERE entity=? AND key=? LIMIT 1",
                     {item["entity"], item["key"]})
                 .isEmpty())
          continue;
      }
      if (item.value("hashFailed").toBool()) {
        ++deferred;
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
      ++committed;
    }
  } catch (const std::exception &e) {
    ok = false;
    if (errorOut) *errorOut = QString::fromUtf8(e.what());
  }
  if (ok) ok = s->db().commit();
  if (!ok) s->db().rollback();
  if (committedOut) *committedOut = ok ? committed : 0;
  if (deferredOut) *deferredOut = ok ? deferred : 0;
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
            int committed = 0, deferred = 0;
            const bool ok = commitPreparedResult(result, &err, &committed, &deferred);
            if (!ok) {
              emitStatus(true);
              if (connection) reply(connection, 500, {{"error", err.isEmpty() ? QStringLiteral("Could not prepare selected music") : err}});
              return;
            }
            if (partial || deferred > 0) {
              const int left = partial ? qMax(1, totalNeed - 100) : deferred;
              message = QString("Preparing selected music (%1 remaining)").arg(left);
              emitStatus(false);
              if (connection) {
                reply(connection, 503,
                      {{"error", QString("Preparing selected music (%1 remaining)").arg(left)},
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
static QString resolveAdbPath(const QString &raw) {
  const QString trimmed = raw.trimmed();
  if (trimmed.isEmpty()) return {};
#ifdef Q_OS_WIN
  const QString bin = QStringLiteral("adb.exe");
#else
  const QString bin = QStringLiteral("adb");
#endif
  auto validBinary = [](const QFileInfo &fi) {
    if (!fi.exists() || !fi.isFile()) return false;
#ifdef Q_OS_WIN
    return fi.fileName().compare(QLatin1String("adb.exe"), Qt::CaseInsensitive) == 0;
#else
    return fi.fileName() == QLatin1String("adb") && fi.isExecutable();
#endif
  };
  const QFileInfo fi(trimmed);
  if (validBinary(fi)) return fi.absoluteFilePath();
  if (fi.exists() && fi.isDir()) {
    for (const QString &rel : {bin, QStringLiteral("platform-tools/") + bin}) {
      const QFileInfo sub(QDir(fi.absoluteFilePath()).filePath(rel));
      if (validBinary(sub)) return sub.absoluteFilePath();
    }
  }
  return {};
}

QString SyncManager::findAdbExecutable(const QString &savedPath, const QStringList &extraRoots) {
  if (const QString saved = resolveAdbPath(savedPath); !saved.isEmpty()) return saved;
#ifdef Q_OS_WIN
  const QString bin = QStringLiteral("adb.exe");
#else
  const QString bin = QStringLiteral("adb");
#endif
  // when tests supply explicit roots, search those first before host PATH or user folders
  auto scanRoot = [&](const QString &root) -> QString {
    if (root.trimmed().isEmpty()) return {};
    const QDir dir(root);
    if (!dir.exists()) return {};
    for (const QString &direct : {bin, QStringLiteral("platform-tools/") + bin}) {
      if (const QString hit = resolveAdbPath(dir.filePath(direct)); !hit.isEmpty()) return hit;
    }
    // catch extracted archives like Downloads/platform-tools-latest-windows/platform-tools/adb.exe
    const auto subdirs = dir.entryInfoList(QDir::Dirs | QDir::NoDotAndDotDot);
    for (const auto &sub : subdirs) {
      const QString name = sub.fileName().toLower();
      if (!name.contains(QLatin1String("platform-tools")) &&
          !name.contains(QLatin1String("android")) &&
          !name.contains(QLatin1String("adb")))
        continue;
      const QDir subDir(sub.absoluteFilePath());
      for (const QString &rel : {bin, QStringLiteral("platform-tools/") + bin}) {
        if (const QString hit = resolveAdbPath(subDir.filePath(rel)); !hit.isEmpty()) return hit;
      }
    }
    return {};
  };
  for (const QString &root : extraRoots) {
    if (const QString hit = scanRoot(root); !hit.isEmpty()) return hit;
  }
  const QString fromPath = QStandardPaths::findExecutable("adb");
  if (!fromPath.isEmpty()) return fromPath;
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
  if (!localAppData.isEmpty()) {
    candidates << localAppData + "/Android/Sdk/platform-tools/" + bin
               << localAppData + "/Microsoft/WinGet/Links/" + bin;
  }
  candidates << home + "/AppData/Local/Android/Sdk/platform-tools/" + bin
             << home + "/platform-tools/" + bin
             << home + "/scoop/shims/" + bin;
  // check fixed local drives (C:, D:, ...) without touching removable or network drives that could stall
  const DWORD driveMask = GetLogicalDrives();
  for (int i = 0; i < 26; ++i) {
    if (!(driveMask & (1u << i))) continue;
    wchar_t rootW[4] = {wchar_t(L'A' + i), L':', L'\\', 0};
    if (GetDriveTypeW(rootW) != DRIVE_FIXED) continue;
    const QString drive = QString("%1:").arg(QChar('A' + i));
    candidates << drive + "/platform-tools/adb.exe"
               << drive + "/Android/platform-tools/adb.exe"
               << drive + "/Android/Sdk/platform-tools/adb.exe";
  }
  for (const char *env : {"ProgramFiles", "ProgramFiles(x86)"}) {
    const QString pf = qEnvironmentVariable(env).trimmed();
    if (!pf.isEmpty()) {
      candidates << pf + "/Android/android-sdk/platform-tools/" + bin
                 << pf + "/Android/Sdk/platform-tools/" + bin
                 << pf + "/platform-tools/" + bin;
    }
  }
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
    if (const QString hit = resolveAdbPath(candidate); !hit.isEmpty()) return hit;
  }
  // also check common user download/extract folders and winget packages so extracting the official zip works without editing PATH
  QStringList userRoots{
      QStandardPaths::writableLocation(QStandardPaths::DownloadLocation),
      QStandardPaths::writableLocation(QStandardPaths::DesktopLocation),
      QStandardPaths::writableLocation(QStandardPaths::DocumentsLocation),
      home,
  };
#ifdef Q_OS_WIN
  if (!localAppData.isEmpty()) userRoots << localAppData + "/Microsoft/WinGet/Packages";
#endif
  for (const QString &root : userRoots) {
    if (const QString hit = scanRoot(root); !hit.isEmpty()) return hit;
  }
  return {};
}

static bool runAdbCommand(const QString &adbPath, const QStringList &args, int timeoutMs,
                          QString *stdoutOut, QString *stderrOut, bool *timedOut = nullptr) {
  QProcess proc;
  proc.setWorkingDirectory(QFileInfo(adbPath).absolutePath());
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

bool SyncManager::setAdbPath(const QString &path) {
  const QString resolved = resolveAdbPath(path);
  if (resolved.isEmpty()) return false;
  s->setSetting("adbPath", resolved);
  return true;
}

QVariantMap SyncManager::chooseAdb() {
  const QString startDir = QStandardPaths::writableLocation(QStandardPaths::DownloadLocation);
#ifdef Q_OS_WIN
  const QString filter = QStringLiteral("ADB executable (adb.exe);;All files (*)");
  const QString title = QStringLiteral("Locate adb.exe");
#else
  const QString filter = QStringLiteral("ADB executable (adb);;All files (*)");
  const QString title = QStringLiteral("Locate adb");
#endif
  const QString picked = QFileDialog::getOpenFileName(
      nullptr, title, startDir.isEmpty() ? QDir::homePath() : startDir, filter);
  if (picked.isEmpty()) return {};
  if (!setAdbPath(picked)) {
    return {{"ok", false},
            {"adbNotFound", true},
            {"message", "Select the adb executable inside your Android platform-tools folder"}};
  }
  return enableUsbSync();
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
  const QString adbPath = findAdbExecutable(s->setting("adbPath").toString());
  if (adbPath.isEmpty())
    return {{"ok", false},
            {"adbNotFound", true},
            {"message", "adb not found: click Locate ADB to pick it from your platform-tools folder, or choose your USB tethering IP above and pair directly"}};
  QString devicesOut, devicesErr;
  bool devicesTimeout = false;
  if (!runAdbCommand(adbPath, {"devices"}, 12000, &devicesOut, &devicesErr, &devicesTimeout)) {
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
      return {{"ok", false}, {"message", "Phone connected, but USB debugging isn't allowed yet: unlock your phone and tap Allow"}};
    if (noPermissions > 0)
      return {{"ok", false}, {"message", "USB phone detected without permission: install android-udev rules or reconnect the cable"}};
    if (offline > 0)
      return {{"ok", false}, {"message", "Phone appears offline over USB: unplug and replug the cable, then try again"}};
    return {{"ok", false}, {"message", "No Android phone detected over USB: enable USB debugging on your phone or use USB tethering"}};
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
  // auto-open a USB pairing code when no phone is paired yet so users arent told to tap a Sync button that doesnt exist yet
  const bool hasPaired = !devices().isEmpty();
  if (!hasPaired) {
    pair(QStringLiteral("127.0.0.1"));
    const QString base = okCount > 1
        ? QString("USB sync ready on %1 devices (port %2) - scan the QR code below on your phone to pair, then tap Sync Now").arg(okCount).arg(activePort)
        : QString("USB sync ready (port %1) - scan the QR code below on your phone to pair, then tap Sync Now").arg(activePort);
    const QString msg = unauthorized > 0
        ? base + QStringLiteral(" (another USB device still needs Allow USB Debugging)")
        : base;
    return {{"ok", true}, {"needsPairing", true}, {"message", msg}};
  }
  if (okCount > 1)
    return {{"ok", true}, {"message", QString("USB sync ready on %1 devices (port %2) - tap Sync Now on your phone").arg(okCount).arg(activePort)}};
  if (unauthorized > 0)
    return {{"ok", true}, {"message", QString("USB sync ready (port %1) - tap Sync Now on your phone (another USB device still needs Allow USB Debugging)").arg(activePort)}};
  return {{"ok", true}, {"message", QString("USB sync ready (port %1) - tap Sync Now on your phone").arg(activePort)}};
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

void SyncManager::setSyncShuffleBlacklist(bool value) {
  if (blacklistSyncAllowed == value) return;
  blacklistSyncAllowed = value;
  s->setSetting("syncShuffleBlacklist", blacklistSyncAllowed);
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
