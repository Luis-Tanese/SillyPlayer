#pragma once
#include <QDateTime>
#include <QHash>
#include <QMutex>
#include <QString>
#include <QStringList>

class ErrorLog {
public:
  explicit ErrorLog(const QString &path) : path(path) {}
  void record(const QString &component, const QString &message,
              QDateTime now = QDateTime::currentDateTimeUtc());
  void clean(QDateTime now = QDateTime::currentDateTimeUtc());
  bool exportTo(const QString &destination,
                const QStringList &diagnostics = {},
                const QString &crashReport = {},
                const QStringList &breadcrumbs = {}) const;

  static QString sanitize(const QString &message);
  static void setActive(ErrorLog *instance);
  static void recordActive(const QString &component, const QString &message);

private:
  QString path;
  mutable QMutex mutex;
  QHash<QString, qint64> recent;
  bool readRecent(QByteArray &rows, QDateTime now) const;
  bool save(const QByteArray &rows) const;
};
