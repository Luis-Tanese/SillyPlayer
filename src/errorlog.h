#pragma once
#include <QDateTime>
#include <QHash>
#include <QString>

class ErrorLog {
public:
  explicit ErrorLog(const QString &path) : path(path) {}
  void record(const QString &component, const QString &message,
              QDateTime now = QDateTime::currentDateTimeUtc());
  void clean(QDateTime now = QDateTime::currentDateTimeUtc());
  bool exportTo(const QString &destination) const;

private:
  QString path;
  QHash<QString, qint64> recent;
  bool readRecent(QByteArray &rows, QDateTime now) const;
  bool save(const QByteArray &rows) const;
};
