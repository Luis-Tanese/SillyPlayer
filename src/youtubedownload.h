#pragma once
#include <QElapsedTimer>
#include <QFile>
#include <QFutureWatcher>
#include <QNetworkAccessManager>
#include <QNetworkReply>
#include <QObject>
#include <QSet>
#include <QVariantMap>
#include <QVector>
#include <atomic>
#include <memory>

class ExtractionService;

// native parallel ranged youtube audio downloader with concurrent cover fetch and TagLib tagging
class YouTubeDownload : public QObject {
  Q_OBJECT
public:
  YouTubeDownload(ExtractionService *extraction, bool useUploaderAsArtist, QObject *parent = nullptr);
  ~YouTubeDownload();

  void start(const QVariantMap &job, bool useCache = true);
  void stop(const QString &state);

  static QString safeFilename(const QString &title, const QString &videoId,
                              const QString &jobId, const QString &ext);

signals:
  void updated(const QVariantMap &changes);
  void finished(const QString &state, const QString &path, const QString &error);
  void fallbackToYtDlp(const QString &reason);

private:
  struct Slice {
    qint64 start = 0;
    qint64 end = 0;
    int retries = 0;
  };

  void requestExtraction(bool useCache);
  void beginTransfer(const QVariantMap &details);
  void startCoverFetch(const QStringList &candidates, int attempt = 0);
  void runProbe();
  void startParallelSlices(qint64 startOffset, qint64 totalLength);
  void pumpSlices();
  void launchSlice(int sliceIdx);
  void checkTransferComplete();
  void runPostProcess();
  void abortNetwork();
  void handleTransferAuthError(int statusCode);
  void failOrFallback(const QString &reason, bool allowFallback);

  ExtractionService *extraction = nullptr;
  bool useUploaderAsArtist = true;
  QNetworkAccessManager *net = nullptr;
  QVariantMap job;
  QVariantMap extractedDetails;
  QString stage;
  QString streamUrl;
  QString streamExt;
  QString userAgent;
  qint64 totalBytes = 0;
  qint64 receivedBytes = 0;
  quint64 extractionToken = 0;
  quint64 transferGen = 0;
  bool refreshedOnce = false;
  bool done = false;
  bool coverDone = false;
  bool slicesDone = false;
  bool cleanupStageOnPostFinish = false;
  QByteArray coverJpeg;
  QFile outputFile;
  QVector<Slice> slices;
  int nextSlice = 0;
  QSet<int> completedSliceSet;
  QSet<QNetworkReply *> activeReplies;
  QNetworkReply *coverReply = nullptr;
  QElapsedTimer progressClock;
  std::shared_ptr<std::atomic_bool> cancelFlag = std::make_shared<std::atomic_bool>(false);
  QFutureWatcher<QVariantMap> *postWatcher = nullptr;
};
