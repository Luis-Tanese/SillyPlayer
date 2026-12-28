#pragma once
#include <QNetworkAccessManager>
#include <QNetworkReply>
#include <QObject>
#include <QSet>
#include <QTimer>
#include <QVariantList>
#include <QVariantMap>
#include <QVector>

class Online;

namespace SpotifyMatcher {
struct Target {
  QString title;
  QString artist;
  QString album;
  QStringList artists;
  double durationSec = 0.0;
  QString isrc;
  int explicitState = -1; // -1 unknown, 0 clean, 1 explicit
};

struct Candidate {
  QString id;
  QString title;
  QString uploader;
  QString url;
  double durationSec = 0.0;
  qint64 viewCount = 0;
  bool verified = false;
  int explicitState = -1;
};

QString slugify(const QString &input);
double ratio(const QString &a, const QString &b);
double scoreCandidate(const Target &target, const Candidate &cand, bool isrcMatch = false);
int pickBest(const Target &target, const QVector<Candidate> &candidates, bool isrcMatch = false);
} // namespace SpotifyMatcher

class SpotifyImporter : public QObject {
  Q_OBJECT
  Q_PROPERTY(QVariantList entries READ entries NOTIFY changed)
  Q_PROPERTY(QString url READ url NOTIFY changed)
  Q_PROPERTY(QString kind READ kind NOTIFY changed)
  Q_PROPERTY(QString title READ title NOTIFY changed)
  Q_PROPERTY(QString owner READ owner NOTIFY changed)
  Q_PROPERTY(QString cover READ cover NOTIFY changed)
  Q_PROPERTY(QString message READ message NOTIFY changed)
  Q_PROPERTY(bool loading READ loading NOTIFY changed)
  Q_PROPERTY(int totalCount READ totalCount NOTIFY changed)
  Q_PROPERTY(int selectedCount READ selectedCount NOTIFY changed)
  Q_PROPERTY(bool allSelected READ allSelected NOTIFY changed)

public:
  explicit SpotifyImporter(Online *online);
  ~SpotifyImporter();

  static QVariantMap parseUrl(const QString &input);
  static QVariantMap parseEmbedHtml(const QByteArray &html, const QString &kind, const QString &id);

  QVariantList entries() const;
  QString url() const { return source; }
  QString kind() const { return m_kind; }
  QString title() const { return m_title; }
  QString owner() const { return m_owner; }
  QString cover() const { return m_cover; }
  QString message() const { return m_status; }
  bool loading() const { return m_loading; }
  int totalCount() const { return m_totalCount; }
  int selectedCount() const { return selected.size(); }
  bool allSelected() const;

  Q_INVOKABLE void show(const QString &input = {});
  Q_INVOKABLE void load(const QString &input);
  Q_INVOKABLE void toggle(const QString &key);
  Q_INVOKABLE void toggleAll();
  Q_INVOKABLE void selectNotInLibrary();
  Q_INVOKABLE void overrideEntryUrl(const QString &key, const QString &audioUrl);
  Q_INVOKABLE QVariantMap download(const QString &audioKind, const QString &destination,
                                   bool again = false, const QString &playlistName = {});
  Q_INVOKABLE void dismiss();
  Q_INVOKABLE void cancel();
  void shutdown();

signals:
  void changed();
  void opened();

private:
  Online *ownerOnline;
  QNetworkAccessManager *net = nullptr;
  QNetworkReply *activeReply = nullptr;
  QTimer netIdleTimer;
  QTimer pageDelayTimer;
  quint64 requestGen = 0;

  QVariantList rows;
  QSet<QString> selected;
  QString source, m_kind, m_id, m_title, m_owner, m_cover, m_status;
  bool m_loading = false;
  bool autoSelectMissing = false;
  int m_totalCount = 0;

  // cached web-player token + persisted query hashes for credential-free playlist pagination
  QString cachedToken;
  qint64 tokenExpiresMs = 0;
  QString clientVersion = QStringLiteral("1.3.2.52.g20a9e685");
  QString contentsHash = QStringLiteral("86dde7b952527c2313c01e4a07d6d51b2c0a372a30a441f8db81e6c24a84f30e");
  QString metadataHash;
  int nextOffset = 0;

  QNetworkAccessManager *ensureNet();
  void scheduleNetCleanup();
  void abortActive();
  void resolveShortLink(const QString &shortUrl, quint64 gen);
  void fetchEmbed(const QString &kind, const QString &id, quint64 gen);
  void startPlaylistPathfinder(const QString &id, quint64 gen);
  void fetchWebPlayerBundle(const QString &bundleUrl, qint64 serverTimeSec, quint64 gen);
  void requestWebToken(const QString &secret, int version, qint64 serverTimeSec, quint64 gen);
  void fetchPlaylistMetadata(quint64 gen);
  void fetchPlaylistPage(quint64 gen);
  void appendTracks(const QVariantList &tracks, bool reset);
  void finishLoading(const QString &statusMsg = {});
};
