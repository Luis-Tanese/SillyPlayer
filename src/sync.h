#pragma once
#include "store.h"
#include <QElapsedTimer>
#include <QFutureWatcher>
#include <QHash>
#include <QObject>
#include <QPointer>
#include <QSet>
#include <QSslConfiguration>
#include <QTcpServer>
#include <QThreadPool>
#include <QTimer>
#include <QUdpSocket>
#include <QVariantMap>
#include <atomic>
#include <functional>
#include <memory>
class QSslSocket;
class SyncServer : public QTcpServer {
public:
  using QTcpServer::QTcpServer;
  std::function<void(qintptr)> accept;

protected:
  void incomingConnection(qintptr descriptor) override { accept(descriptor); }
};
class SyncManager : public QObject {
  Q_OBJECT
  Q_PROPERTY(bool enabled READ enabled NOTIFY statusChanged)
  Q_PROPERTY(bool discoveryEnabled READ discoveryEnabled NOTIFY statusChanged)
  Q_PROPERTY(bool syncShuffleBlacklist READ syncShuffleBlacklist NOTIFY statusChanged)
  Q_PROPERTY(bool busy READ busy NOTIFY statusChanged)
  Q_PROPERTY(double progress READ progress NOTIFY statusChanged)
  Q_PROPERTY(QString status READ status NOTIFY statusChanged)
  Q_PROPERTY(QString pairingLink READ pairingLink NOTIFY pairingChanged)
  Q_PROPERTY(QString pairingQr READ pairingQr NOTIFY pairingChanged)
  Q_PROPERTY(QStringList addresses READ addresses NOTIFY addressesChanged)
  Q_PROPERTY(QVariantList devices READ devices NOTIFY devicesChanged)
  Q_PROPERTY(QVariantList conflicts READ conflicts NOTIFY conflictsChanged)
  Q_PROPERTY(QVariantMap resolutionSummary READ resolutionSummary NOTIFY resolutionProgressChanged)
public:
  explicit SyncManager(Store *store, QObject *parent = nullptr, quint16 port = 43817);
  ~SyncManager();
  bool enabled() const { return server.isListening(); }
  bool discoveryEnabled() const { return discoveryAllowed; }
  Q_INVOKABLE void setDiscoveryEnabled(bool value);
  bool syncShuffleBlacklist() const { return blacklistSyncAllowed; }
  Q_INVOKABLE void setSyncShuffleBlacklist(bool value);
  Q_INVOKABLE void refreshAddresses();
  bool busy() const {
    return preparing || scopedPreparing || exchanging || resolving || transferring ||
           activeBlobReads > 0 || activeBlobWrites > 0;
  }
  double progress() const { return progressValue; }
  QString status() const { return message; }
  QString pairingLink() const { return link; }
  QString pairingQr() const { return qr; }
  QStringList addresses() const;
  QVariantList devices() const;
  QVariantList conflicts() const;
  QVariantMap resolutionSummary() const { return resolutionResult; }
  Q_INVOKABLE void setEnabled(bool value);
  Q_INVOKABLE void pair(const QString &address, const QString &replacement = QString());
  Q_INVOKABLE void copyLink();
  Q_INVOKABLE void revoke(const QString &device);
  Q_INVOKABLE void resolve(const QString &id, bool usePhone, qint64 expectedRevision = -1, const QString &expectedPhone = QString());
  Q_INVOKABLE void resolveMany(const QVariantList &snapshots, bool usePhone);
  Q_INVOKABLE void cancelResolutions();
  Q_INVOKABLE void prepare();
  Q_INVOKABLE QVariantMap enableUsbSync();
  Q_INVOKABLE QVariantMap chooseAdb();
  Q_INVOKABLE bool setAdbPath(const QString &path);
  static QString findAdbExecutable(const QString &savedPath = {}, const QStringList &extraRoots = {});
  static QVariantMap parseAdbDevices(const QString &output);
  QString fingerprintPrefix() const { return fingerprint.left(12); }
  quint16 activePort() const { return server.isListening() ? server.serverPort() : listenPort; }
  void shutdown();
  // protocol operations are public for isolated fixture checks, TLS routes call the same implementation
  static constexpr quint16 kDiscoveryPort = 43818;
  static QByteArray gzipCompress(const QByteArray &data);
  static bool gzipDecompress(const QByteArray &data, QByteArray *out, int maxBytes = 16 * 1024 * 1024);
  static QByteArray discoveryReplyPayload(const QByteArray &probe, const QByteArray &key,
                                          quint16 port, qint64 now);
  static QVariantList mergeEqPresets(const QVariantList &local, const QVariantList &remote);
  static QVariantMap mergeEqState(const QVariantMap &local, const QVariantMap &remote,
                                  const QVariantList &mergedPresets);
  static QVariantMap mergeShuffleBlacklist(const QVariantMap &local, const QVariantMap &remote);
  void resetLocalState();
  QVariantMap catalog() const;
  QVariantMap scopedSnapshot(const QStringList &trackIds, const QStringList &collectionIds,
                             bool includeLikes = true) const;
  QVariantMap exchange(const QString &peer, const QVariantList &operations, bool scoped = false);
  QVariantMap changes(qint64 cursor, int limit = 200) const;
  void markDirty();
  void setMaintenanceGuard(std::function<bool()> guard) { maintenanceGuard = std::move(guard); }
  void setFileWriteHooks(std::function<QVariantMap(const QStringList &)> beforeWrite,
                         std::function<void(const QVariantMap &)> afterWrite) {
    beforeFileWrite = std::move(beforeWrite);
    afterFileWrite = std::move(afterWrite);
  }
signals:
  void changed();
  void statusChanged();
  void pairingChanged();
  void addressesChanged();
  void devicesChanged();
  void conflictsChanged();
  void applied();
  void presetsChanged();
  void shuffleBlacklistChanged();
  void aboutToApply();
  void resolutionProgressChanged();
  void fileReceived(const QString &path, const QVariantMap &source);
  void error(const QString &message);

private:
  Store *s;
  SyncServer server, loopback6Server;
  QUdpSocket discovery;
  QHash<QString, SyncServer *> lanServers;
  QHash<QString, int> prefixes;
  bool discoveryAllowed = false;
  bool blacklistSyncAllowed = false;
  QHash<QByteArray, QString> pairedKeys;
  QHash<QByteArray, qint64> recentProbes;
  QSslConfiguration tls;
  QString message = "Sync is off", link, qr, pairToken, fingerprint;
  QString certPath, keyPath, stateDir, pairReplacement;
  QStringList cachedAddresses;
  quint16 listenPort;
  qint64 pairUntil = 0, prepareTotal = 0;
  double progressValue = -1;
  bool preparing = false, scopedPreparing = false, exchanging = false, resolving = false,
       transferring = false, resolutionCancelled = false, closing = false,
       legacyRepairRan = false, pendingApplied = false;
  int transferFiles = 0;
  QVariantMap resolutionResult;
  std::function<bool()> maintenanceGuard;
  std::function<QVariantMap(const QStringList &)> beforeFileWrite;
  std::function<void(const QVariantMap &)> afterFileWrite;
  std::shared_ptr<std::atomic_bool> prepareStop = std::make_shared<std::atomic_bool>(false);
  QThreadPool syncPool;
  QElapsedTimer statusThrottle;
  bool maintenance() const { return maintenanceGuard && maintenanceGuard(); }
  void closeListeners();
  bool localPeer(const QHostAddress &peer, const QHostAddress &local = {}) const;
  void refreshPairedKeys();
  void emitStatus(bool force = false);
  void noteTransferActivity(const QString &detail = QString(), bool countFile = false);
  void finishTransferActivity();
  void scheduleApplied();
  void flushApplied();
  void cleanupStaleIncoming();
  void touchPeerLastSeen(const QString &peer);
  bool hasNonCounterDirty() const;
  bool hasDirtyForOperations(const QVariantList &operations) const;
  QVariantMap beginExchange(bool scoped = false, const QVariantList &operations = {});
  QVariantMap applyOperations(const QString &peer, const QVariantList &operations);
  void finishExchange();
  void exchangeAsync(QSslSocket *socket, const QString &peer, const QVariantList &operations,
                     bool scoped = false);
  void handleScopedPull(QSslSocket *socket, const QStringList &trackIds,
                        const QStringList &collectionIds, bool includeLikes);
  bool commitLightweightScope(const QStringList &trackIds, const QStringList &collectionIds,
                              bool includeLikes);
  QVariantList buildPrepareItems(const QVariantList &dirtyRows) const;
  bool commitPreparedResult(const QVariantMap &result, QString *errorOut,
                            int *committedOut = nullptr, int *deferredOut = nullptr);
  QVariantMap resolveConflict(const QString &id, bool usePhone, qint64 expectedRevision,
                              const QString &expectedPhone, const QString &peer = QString(), bool tracksOnly = false);
  void startResolutions(const QVariantList &snapshots, bool usePhone, const QString &peer,
                        QSslSocket *socket = nullptr);
  QTimer debounce, expiry, appliedTimer, transferIdleTimer, addressRefreshTimer;
  QFutureWatcher<QVariantMap> worker;
  QSet<QSslSocket *> sockets, blobSockets;
  QSet<QString> activeUploads, activePublishHashes;
  QHash<QString, qint64> lastSeenWritten;
  int activeBlobReads = 0, activeBlobWrites = 0;
  QHash<QString, QPair<qint64, int>> pairingAttempts, authAttempts;
  QString matchPeerToken(const QByteArray &digest) const;
  void accept(qintptr descriptor);
  void startDiscovery();
  void stopDiscovery();
  void handleDiscoveryDatagram();
  void processRequest(QSslSocket *socket);
  void route(QSslSocket *socket, const QString &method, const QString &target,
             const QMap<QString, QString> &headers, QByteArray body, const QString &peer);
  void finishReply(QSslSocket *socket, bool keep);
  void reply(QSslSocket *socket, int status, const QVariantMap &json);
  void rawReply(QSslSocket *socket, int status, const QByteArray &body,
                const QByteArray &type = "application/json",
                const QByteArray &headers = {});
  void pumpStream(QSslSocket *socket, const QByteArray &head,
                  std::shared_ptr<QIODevice> source, qint64 remaining,
                  bool keep, std::function<bool(bool)> onFinish = {});
  void streamFileReply(QSslSocket *socket, const QString &path, qint64 offset,
                       qint64 totalSize, qint64 expectedMtime);
  void initializeTls();
  QVariantMap wire(const QString &entity, const QString &key,
                   const QVariantMap &hashes = {}) const;
  bool apply(const QString &entity, const QString &key, const QVariant &payload,
             QString *why);
  qint64 commitEntity(const QString &entity, const QString &key,
                      const QVariant &payload, const QString &author, bool force = false);
  void finishUpload(QSslSocket *socket, const QString &uploadKey, const QString &hash,
                    const QString &file);
  QString canonicalKey(const QString &peer, const QString &entity,
                       const QString &key) const;
  QVariantMap rewrite(const QString &peer, const QString &entity,
                      QVariantMap payload) const;
};
