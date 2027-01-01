#pragma once
#include "store.h"
#include <QNetworkAccessManager>
#include <QObject>
#include <QTimer>

struct ScrobbleTrack {
  QString title, artist, album;
  int durationSec = 0;
  qint64 listenedAtSec = 0;
};

class Scrobbler : public QObject {
  Q_OBJECT
  Q_PROPERTY(QString status READ status NOTIFY statusChanged)
  Q_PROPERTY(QString lbStatus READ lbStatus NOTIFY statusChanged)
  Q_PROPERTY(bool lbError READ lbError NOTIFY statusChanged)
  Q_PROPERTY(bool lbBusy READ lbBusy NOTIFY statusChanged)
  Q_PROPERTY(QString lfmStatus READ lfmStatus NOTIFY statusChanged)
  Q_PROPERTY(bool lfmError READ lfmError NOTIFY statusChanged)
  Q_PROPERTY(bool lfmBusy READ lfmBusy NOTIFY statusChanged)
  Q_PROPERTY(int queuedCount READ queuedCount NOTIFY queueChanged)
  Q_PROPERTY(bool busy READ busy NOTIFY statusChanged)
public:
  explicit Scrobbler(Store *store, QObject *parent = nullptr);

  QString status() const { return m_status; }
  QString lbStatus() const { return m_lbStatus; }
  bool lbError() const { return m_lbError; }
  bool lbBusy() const { return m_lbBusy; }
  QString lfmStatus() const { return m_lfmStatus; }
  bool lfmError() const { return m_lfmError; }
  bool lfmBusy() const { return m_lfmBusy; }
  int queuedCount() const;
  bool busy() const { return m_lbBusy || m_lfmBusy; }

  void reloadSettings();
  void notifyNowPlaying(const ScrobbleTrack &track);
  void enqueueScrobble(const ScrobbleTrack &track);
  Q_INVOKABLE void flushQueue();
  Q_INVOKABLE void testListenBrainz();
  Q_INVOKABLE void authenticateLastFm(const QString &username, const QString &password);
  Q_INVOKABLE void disconnectLastFm();
  void releaseNetwork();

  static QByteArray buildListenBrainzPayload(const QList<ScrobbleTrack> &tracks, bool playingNow);
  static QString signLastFmParams(const QMap<QString, QString> &params, const QString &secret);
  static QString normalizeBaseUrl(const QString &raw);
  static QString sanitizeToken(const QString &raw);

signals:
  void statusChanged();
  void queueChanged();
  void credentialsChanged();
  void errorLogged(const QString &message);

private:
  QNetworkAccessManager *netManager();
  QNetworkRequest lbRequest(const QString &path, int timeoutMs = 15000, bool withJsonBody = true) const;
  QNetworkReply *postLastFm(QMap<QString, QString> params, int timeoutMs = 15000);
  void dropQueued(const QList<qint64> &ids);
  bool hasQueued(const QString &service) const;
  void flushListenBrainz();
  void flushListenBrainzSingle(const QList<qint64> &ids, const QList<ScrobbleTrack> &tracks, int idx);
  void flushLastFm();
  void setStatus(const QString &text);
  void setLbStatus(const QString &text, bool isError = false);
  void setLfmStatus(const QString &text, bool isError = false);
  bool lbReady() const { return lbEnabled && !lbToken.isEmpty(); }
  bool lfmReady() const { return lfmEnabled && !lfmApiKey.isEmpty() && !lfmApiSecret.isEmpty() && !lfmSessionKey.isEmpty(); }

  Store *s = nullptr;
  QNetworkAccessManager *net = nullptr;
  QTimer retryTimer;
  QString m_status, m_lbStatus, m_lfmStatus, lbToken, lbBaseUrl = "https://api.listenbrainz.org", lfmApiKey, lfmApiSecret, lfmSessionKey;
  bool m_lbBusy = false, m_lfmBusy = false, m_lbError = false, m_lfmError = false;
  bool lbFlushing = false, lfmFlushing = false, privateMode = false, lbEnabled = false, lfmEnabled = false;
};
