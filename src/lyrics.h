#pragma once
#include "player.h"
#include "store.h"
#include <QNetworkAccessManager>
#include <QNetworkReply>
#include <QObject>
#include <QSet>
#include <QTimer>
#include <QVariantList>
#include <QVariantMap>
#include <QVector>
#include <functional>

struct LyricLine {
  int timeMs = 0;
  QString text;
};

struct ParsedLyrics {
  QVector<LyricLine> lines;
  bool synced = false;
  int tagOffsetMs = 0;
  int lengthMs = 0;
  QString plainText;
};

class LyricsManager : public QObject {
  Q_OBJECT
  Q_PROPERTY(QString trackId READ trackId NOTIFY changed)
  Q_PROPERTY(QVariantList lines READ lines NOTIFY changed)
  Q_PROPERTY(QString rawText READ rawText NOTIFY changed)
  Q_PROPERTY(bool synced READ synced NOTIFY changed)
  Q_PROPERTY(bool hasLyrics READ hasLyrics NOTIFY changed)
  Q_PROPERTY(int activeIndex READ activeIndex NOTIFY activeIndexChanged)
  Q_PROPERTY(int offsetMs READ offsetMs NOTIFY changed)
  Q_PROPERTY(QString source READ source NOTIFY changed)
  Q_PROPERTY(bool picked READ picked NOTIFY changed)
  Q_PROPERTY(bool suppressed READ suppressed NOTIFY changed)
  Q_PROPERTY(bool loading READ loading NOTIFY changed)
  Q_PROPERTY(QString status READ status NOTIFY changed)
  Q_PROPERTY(QString error READ error NOTIFY changed)
  Q_PROPERTY(bool panelActive READ panelActive WRITE setPanelActive NOTIFY panelActiveChanged)
  Q_PROPERTY(QVariantList searchResults READ searchResults NOTIFY searchChanged)
  Q_PROPERTY(bool searching READ searching NOTIFY searchChanged)
  Q_PROPERTY(QString searchError READ searchError NOTIFY searchChanged)

public:
  LyricsManager(Store *store, Player *player, QObject *parent = nullptr);
  ~LyricsManager();

  // pure helpers exposed for unit testing and sync/import reuse
  static bool looksSynced(const QString &text);
  static ParsedLyrics parse(const QString &text, double trackDurationSec = 0.0);
  static double timelineMisfit(const ParsedLyrics &parsed, double trackDurationSec);
  static bool isPlausible(const ParsedLyrics &parsed, double trackDurationSec);
  static QString readEmbeddedLyrics(const QString &audioPath);
  static QString writeEmbeddedLyrics(const QString &audioPath, const QString &lyricsText);
  static QString managedSidecarPath(const QString &trackId, const QString &musicDir);
  static QString siblingSidecarPath(const QString &audioPath);

  void setTrackProvider(std::function<QVariantMap()> provider) { currentTrackProvider = std::move(provider); }
  void setSettingsProvider(std::function<QVariantMap()> provider) { settingsProvider = std::move(provider); }
  void setFileWriteHooks(std::function<QVariantMap(const QStringList &)> beforeWrite,
                         std::function<void(const QVariantMap &)> afterWrite) {
    beforeFileWrite = std::move(beforeWrite);
    afterFileWrite = std::move(afterWrite);
  }

  QString trackId() const { return m_trackId; }
  QVariantList lines() const { return m_linesVariant; }
  QString rawText() const { return m_rawText; }
  bool synced() const { return m_synced; }
  bool hasLyrics() const { return !m_parsed.lines.isEmpty(); }
  int activeIndex() const { return m_activeIndex; }
  int offsetMs() const { return m_offsetMs; }
  QString source() const { return m_source; }
  bool picked() const { return m_picked; }
  bool suppressed() const { return m_suppressed; }
  bool loading() const { return m_loading; }
  QString status() const { return m_status; }
  QString error() const { return m_error; }
  bool panelActive() const { return m_panelActive; }
  QVariantList searchResults() const { return m_searchResults; }
  bool searching() const { return m_searching; }
  QString searchError() const { return m_searchError; }

  void setPanelActive(bool active);
  void setApiBaseUrl(const QString &baseUrl) { apiBaseUrl = baseUrl; }
  void loadForCurrentTrack(bool forceOnline = false);
  void reloadFromStore();
  void onTrackMetadataUpdated(const QString &id);
  void cancelOnlineWork();
  void shutdown();

  Q_INVOKABLE void seekToLine(int index);
  Q_INVOKABLE void setOffsetMs(int ms);
  Q_INVOKABLE void nudgeOffset(int deltaMs);
  Q_INVOKABLE void calibrateLineNow(int index);
  Q_INVOKABLE void refresh();
  Q_INVOKABLE void searchOnline(const QString &query, const QString &artist = {});
  Q_INVOKABLE void clearSearch();
  Q_INVOKABLE void pickSearchResult(int index);
  Q_INVOKABLE void saveManualLyrics(const QString &text);
  Q_INVOKABLE void clearLyrics(bool suppressAuto = false);
  Q_INVOKABLE void setSuppressed(bool suppress);
  Q_INVOKABLE QVariantMap embedCurrentIntoFile();

signals:
  void changed();
  void activeIndexChanged();
  void panelActiveChanged();
  void searchChanged();
  void lyricsStored(const QString &trackId);

private:
  Store *s;
  Player *p;
  std::function<QVariantMap()> currentTrackProvider;
  std::function<QVariantMap()> settingsProvider;
  std::function<QVariantMap(const QStringList &)> beforeFileWrite;
  std::function<void(const QVariantMap &)> afterFileWrite;

  QString m_trackId;
  QString m_audioPath;
  double m_trackDuration = 0.0;
  QString m_rawText;
  ParsedLyrics m_parsed;
  QVariantList m_linesVariant;
  bool m_synced = false;
  int m_activeIndex = -1;
  int m_offsetMs = 0;
  QString m_source;
  bool m_picked = false;
  bool m_suppressed = false;
  bool m_loading = false;
  QString m_status;
  QString m_error;
  bool m_panelActive = false;

  QVariantList m_searchResults;
  bool m_searching = false;
  QString m_searchError;

  // event-driven next-line wake timer so desktop stays idle when closed or paused
  QTimer lineTimer;
  QTimer netIdleTimer;
  QNetworkAccessManager *net = nullptr;
  QNetworkReply *activeFetch = nullptr;
  QNetworkReply *activeSearch = nullptr;
  QSet<QString> inFlightTracks;
  qint64 rateLimitedUntilMs = 0;
  bool closing = false;
  bool activeFetchForced = false;
  quint64 fetchGeneration = 0;
  quint64 searchGeneration = 0;
  QString apiBaseUrl = QStringLiteral("https://lrclib.net");

  QNetworkAccessManager *ensureNet();
  void scheduleNetCleanup();
  void abortActiveFetch();
  void abortActiveSearch();
  void invalidatePendingFetch();
  void applyLoaded(const QString &text, const QString &source, int offsetMs, bool picked, bool suppressed);
  bool saveToStore(const QString &trackId, const QString &text, bool synced, const QString &source,
                   int offsetMs, bool picked, bool suppressed, qint64 fetchedAt);
  void mirrorSidecar(const QString &trackId, const QString &text);
  void fetchOnlineForTrack(const QVariantMap &track, bool force, bool allowFallbackSearch);
  void fetchFallbackSearch(const QVariantMap &track, quint64 generation, bool force);
  QString writeEmbeddedLyricsGuarded(const QString &audioPath, const QString &lyricsText);
  void handleRateLimit(QNetworkReply *reply);
  void rescheduleTimer();
  int findActiveLine(double positionMs) const;
  QString musicDir() const;
  bool autoFetchEnabled() const;
  bool saveSidecarEnabled() const;
  bool embedOnSaveEnabled() const;
  bool privateMode() const;
};
