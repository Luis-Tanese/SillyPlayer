#include "errorlog.h"
#include <QFile>
#include <QRegularExpression>
#include <QSaveFile>
#include <QSysInfo>

namespace {
constexpr int maxBytes = 64 * 1024;

// tool output and player errors can include signed URLs, song names and full paths
QString reason(const QString &message) {
  static const QRegularExpression http(R"(\bHTTP(?: error)?[ :]+([45]\d\d)\b)", QRegularExpression::CaseInsensitiveOption);
  const auto match = http.match(message);
  if (match.hasMatch()) return "HTTP " + match.captured(1);
  static const QStringList reasons = {
      "file not found", "no such file", "permission denied", "no space", "disk full",
      "not writable", "cannot write", "cannot read", "write failed", "read failed",
      "timed out", "timeout", "connection refused", "connection reset", "host not found",
      "certificate", "TLS", "network", "unsupported", "not supported", "unknown format",
      "unrecognized file format", "error loading file", "loading failed", "audio output",
      "audio initialization", "failed to open", "decoder", "codec", "seek", "mpv",
      "no playable audio", "unavailable", "not available", "not found", "no longer exists",
      "cannot start", "could not start", "ffprobe", "ffmpeg", "yt-dlp", "metadata",
      "verified output", "indexing", "indexed", "database", "sqlite", "playlist",
      "folder", "could not save", "could not open", "invalid", "busy", "sync", "address",
      "listening", "trash", "cover", "speed", "volume", "queue", "backup", "restore"};
  for (const auto &label : reasons)
    if (message.contains(label, Qt::CaseInsensitive)) return label;
  return "unspecified error";
}
}

bool ErrorLog::readRecent(QByteArray &rows, QDateTime now) const {
  QFile file(path);
  if (!file.exists()) return true;
  if (!file.open(QIODevice::ReadOnly)) return false;
  if (file.size() > maxBytes) {
    if (!file.seek(file.size() - maxBytes)) return false;
    file.readLine();
  }
  const auto cutoff = now.addDays(-7);
  while (!file.atEnd()) {
    const auto line = file.readLine();
    const auto time = QDateTime::fromString(QString::fromLatin1(line.left(24)), Qt::ISODateWithMs);
    if (time.isValid() && time >= cutoff && time <= now && line.endsWith('\n')) rows += line;
  }
  return file.error() == QFile::NoError;
}

bool ErrorLog::save(const QByteArray &rows) const {
  QSaveFile file(path);
  return file.open(QIODevice::WriteOnly) && file.write(rows) == rows.size() && file.commit();
}

void ErrorLog::record(const QString &component, const QString &message, QDateTime now) {
  const auto key = component + " | " + reason(message);
  const auto ms = now.toMSecsSinceEpoch();
  recent.removeIf([ms](auto entry) { return entry.value() <= ms - 60000 || entry.value() > ms; });
  if (recent.contains(key) || recent.size() >= 20) return;
  recent.insert(key, ms);
  QByteArray rows;
  if (!readRecent(rows, now)) return;
  rows += now.toUTC().toString(Qt::ISODateWithMs).toLatin1() + " " SILLYPLAYER_VERSION " | " + key.left(180).toUtf8() + '\n';
  if (rows.size() > maxBytes) rows.remove(0, rows.indexOf('\n', rows.size() - maxBytes) + 1);
  save(rows);
}

void ErrorLog::clean(QDateTime now) {
  QByteArray rows;
  if (!readRecent(rows, now)) return;
  if (rows.isEmpty()) QFile::remove(path);
  else if (QFile(path).size() != rows.size()) save(rows);
}

bool ErrorLog::exportTo(const QString &destination) const {
  QByteArray rows;
  if (!readRecent(rows, QDateTime::currentDateTimeUtc())) return false;
  const QByteArray header = "SillyPlayer " SILLYPLAYER_VERSION " | " + QSysInfo::productType().toUtf8() +
      " " + QSysInfo::productVersion().toUtf8() + " | Qt " + qVersion() + "\nUTC | version | component | error\n";
  if (rows.isEmpty()) rows = "No recent errors recorded.\n";
  if (header.size() + rows.size() > maxBytes)
    rows.remove(0, rows.indexOf('\n', rows.size() + header.size() - maxBytes) + 1);
  QSaveFile file(destination);
  return file.open(QIODevice::WriteOnly) && file.write(header + rows) == header.size() + rows.size() && file.commit();
}
