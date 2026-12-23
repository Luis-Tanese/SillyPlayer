#pragma once
#include <QHash>
#include <QNetworkAccessManager>
#include <QNetworkReply>
#include <QObject>
#include <QSet>
#include <QVariantMap>
#include <QVector>
#include <functional>

// direct youtube innertube extractor using the visionos client to skip webpage scraping and js challenges
class YouTubeInnerTube : public QObject {
  Q_OBJECT
public:
  struct ParseResult {
    bool ok = false;
    bool needsVisitorRefresh = false;
    QString fatalError;
    QVariantMap details;
  };

  using Callback = std::function<void(const QVariantMap &details, const QString &fatalError, bool fallback)>;

  explicit YouTubeInnerTube(QObject *parent = nullptr);
  ~YouTubeInnerTube();

  static QString userAgent();
  static QByteArray buildVisitorPayload();
  static QByteArray buildPlayerPayload(const QString &videoId, const QString &visitorData);
  static ParseResult parsePlayerResponse(const QByteArray &json, const QString &videoId);

  void warmUp();
  void invalidateVisitor(const QString &expected = {});
  void setEndpoints(const QString &visitorUrl, const QString &playerUrl);
  quint64 extract(const QString &videoId, Callback callback);
  void cancel(quint64 token);
  void shutdown();

private:
  struct Request {
    QString videoId;
    Callback callback;
    QNetworkReply *reply = nullptr;
    QVariantMap pendingDetails;
    QString visitorUsed;
    QSet<QString> rejectedVisitors;
    int attempts = 0;
  };

  QNetworkAccessManager *ensureNetwork();
  void fetchVisitor();
  void startPlayerRequest(quint64 token);
  void startProbeRequest(quint64 token);
  void retryWithFreshVisitor(quint64 token, const QString &failedVisitor);
  void finishRequest(quint64 token, const QVariantMap &details, const QString &fatalError, bool fallback);

  QNetworkAccessManager *net = nullptr;
  QNetworkReply *visitorReply = nullptr;
  QString visitorEndpoint;
  QString playerEndpoint;
  QString cachedVisitor;
  qint64 visitorFetchedAt = 0;
  quint64 nextToken = 0;
  bool closing = false;
  QHash<quint64, Request> active;
  QVector<quint64> waitingForVisitor;
};
