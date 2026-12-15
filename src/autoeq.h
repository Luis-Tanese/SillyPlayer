#pragma once
#include <QNetworkAccessManager>
#include <QObject>
#include <QVariantList>
#include <QVariantMap>

class AutoEq : public QObject {
  Q_OBJECT
  Q_PROPERTY(bool busy READ busy NOTIFY changed)
  Q_PROPERTY(QString status READ status NOTIFY changed)
  Q_PROPERTY(QVariantList results READ results NOTIFY changed)
public:
  struct IndexEntry { QString name, source, path; };

  explicit AutoEq(const QString &cacheDir, QObject *parent = nullptr);
  bool busy() const { return m_busy; }
  QString status() const { return m_status; }
  QVariantList results() const { return m_results; }

  Q_INVOKABLE void search(const QString &query);
  Q_INVOKABLE void fetchProfile(const QString &path, const QString &name);
  void releaseMemory();

  static QList<IndexEntry> parseIndex(const QByteArray &markdown);
  static QVariantMap parseProfileText(const QString &text);

signals:
  void changed();
  void profileReady(const QString &name, const QVariantList &gains, double preampDb);

private:
  QNetworkAccessManager *netManager();
  QNetworkReply *get(const QString &url);
  void finish(const QString &status);
  void ensureCachedIndexLoaded();
  void runLocalSearch(const QString &query);
  void fetchProfileUrl(const QString &url, const QString &name, const QString &fallbackUrl);

  QString cacheFile, m_status;
  QNetworkAccessManager *net = nullptr;
  QList<IndexEntry> index;
  QVariantList m_results;
  bool m_busy = false, indexFetched = false, diskChecked = false;
};
