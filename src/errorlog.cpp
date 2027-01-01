#include "errorlog.h"
#include "crashhandler.h"
#include <QFile>
#include <QMutexLocker>
#include <QRegularExpression>
#include <QSaveFile>
#include <QSysInfo>
#include <QUrl>

namespace {
constexpr int maxBytes = 64 * 1024;
constexpr int maxMessageLen = 320;
constexpr int maxCrashSectionBytes = 10 * 1024;
constexpr int maxBreadcrumbSectionBytes = 4 * 1024;

QMutex gActiveMutex;
ErrorLog *gActiveLog = nullptr;

// keep only safe non-identifying file extensions when redacting local paths
QString redactedPathPlaceholder(const QString &rawPath) {
  static const QRegularExpression extRx(
      R"(\.(mp3|flac|ogg|opus|wav|m4a|aac|webm|mkv|mp4|wma|aiff|alac|m3u|m3u8|sqlite3|db|zip|json|jpg|jpeg|png|webp|lrc|ttf|otf|dll|so|exe)\z)",
      QRegularExpression::CaseInsensitiveOption);
  const auto m = extRx.match(rawPath);
  return m.hasMatch() ? ("<path:." + m.captured(1).toLower() + ">") : QStringLiteral("<path>");
}

void replacePathRegex(QString &text, const QRegularExpression &rx) {
  QString out;
  out.reserve(text.size());
  qsizetype last = 0;
  auto it = rx.globalMatch(text);
  while (it.hasNext()) {
    const auto m = it.next();
    out += text.mid(last, m.capturedStart() - last);
    out += redactedPathPlaceholder(m.captured(0));
    last = m.capturedEnd();
  }
  out += text.mid(last);
  text = out;
}

QByteArray trimToBudgetKeepingTail(const QByteArray &rows, int budget) {
  if (budget <= 0) return {};
  if (rows.size() <= budget) return rows;
  const int cut = rows.indexOf('\n', rows.size() - budget);
  if (cut < 0 || cut + 1 >= rows.size()) return rows.right(budget);
  return rows.mid(cut + 1);
}
} // namespace

QString ErrorLog::sanitize(const QString &message) {
  QString out = message;
  // collapse newlines and control characters into single spaces so log lines stay parseable
  for (QChar &c : out) {
    if (c.unicode() < 0x20 || c.unicode() == 0x7F) c = QChar(' ');
  }
  out = out.trimmed();
  if (out.isEmpty()) return QStringLiteral("unspecified error");

  // scrub raw song titles embedded in user-facing unavailability dialogs
  static const QRegularExpression songUnavailRx(R"(^Song unavailable:\s*.*$)",
                                                QRegularExpression::CaseInsensitiveOption);
  if (songUnavailRx.match(out).hasMatch()) return QStringLiteral("song unavailable");

  // normalize HTTP status wording while preserving surrounding context
  static const QRegularExpression httpRx(R"(\bHTTP(?: error)?[ :]+([45]\d\d)\b)",
                                         QRegularExpression::CaseInsensitiveOption);
  out.replace(httpRx, QStringLiteral("HTTP \\1"));

  // redact embedded credentials, query strings, fragments, and non-public hosts in http/https urls
  static const QRegularExpression urlRx(R"(\bhttps?://[^\s"'<>)\]}]+)",
                                        QRegularExpression::CaseInsensitiveOption);
  {
    QString rebuilt;
    rebuilt.reserve(out.size());
    qsizetype last = 0;
    auto it = urlRx.globalMatch(out);
    while (it.hasNext()) {
      const auto m = it.next();
      rebuilt += out.mid(last, m.capturedStart() - last);
      const QUrl u(m.captured(0));
      const QString host = u.host().toLower();
      const bool publicService =
          host == "youtube.com" || host.endsWith(".youtube.com") || host == "youtu.be" ||
          host.endsWith(".googlevideo.com") || host == "soundcloud.com" || host.endsWith(".soundcloud.com") ||
          host == "spotify.com" || host.endsWith(".spotify.com") || host == "api.listenbrainz.org" ||
          host == "ws.audioscrobbler.com" || host == "lrclib.net" || host == "github.com" ||
          host == "api.github.com";
      if (u.isValid() && publicService)
        rebuilt += u.scheme().toLower() + "://" + host + (u.hasQuery() ? QStringLiteral("?[redacted]") : QString());
      else
        rebuilt += QStringLiteral("<url>");
      last = m.capturedEnd();
    }
    rebuilt += out.mid(last);
    out = rebuilt;
  }

  // redact auth headers and secret key-value parameters
  static const QRegularExpression authHeaderRx(
      R"(\b(Authorization|Bearer|Token)\s*[:=]?\s*[A-Za-z0-9._~+/=-]{6,})",
      QRegularExpression::CaseInsensitiveOption);
  out.replace(authHeaderRx, QStringLiteral("\\1 [redacted]"));
  static const QRegularExpression secretParamRx(
      R"(\b(token|api_key|api_sig|sk|secret|password|passwd|credential|session_?key)\s*[:=]\s*[^\s,;)\]]+)",
      QRegularExpression::CaseInsensitiveOption);
  out.replace(secretParamRx, QStringLiteral("\\1=[redacted]"));

  // redact local file urls, windows paths, unc paths, and unix user/system paths while keeping qrc:/ intact
  static const QRegularExpression fileUrlRx(R"(file:///[^\s"',;)\]}]+)",
                                            QRegularExpression::CaseInsensitiveOption);
  replacePathRegex(out, fileUrlRx);
  static const QRegularExpression winPathRx(R"((?:[A-Za-z]:\\|\\\\[^\\\s]+\\)[^\s"',;)\]}]+)");
  replacePathRegex(out, winPathRx);
  static const QRegularExpression unixPathRx(
      R"((?<![A-Za-z0-9_:/.-])/(?:home|Users|tmp|var|mnt|media|run|opt|etc|root|Volumes|private|srv)/[^\s"',;)\]}]+)");
  replacePathRegex(out, unixPathRx);

  static const QRegularExpression multiSpaceRx(R"(\s{2,})");
  out.replace(multiSpaceRx, QStringLiteral(" "));
  out = out.trimmed();
  if (out.isEmpty()) return QStringLiteral("unspecified error");
  if (out.size() > maxMessageLen) out = out.left(maxMessageLen - 3) + QStringLiteral("...");
  return out;
}

void ErrorLog::setActive(ErrorLog *instance) {
  QMutexLocker lock(&gActiveMutex);
  gActiveLog = instance;
}

void ErrorLog::recordActive(const QString &component, const QString &message) {
  QMutexLocker lock(&gActiveMutex);
  if (gActiveLog) gActiveLog->record(component, message);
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
  const auto upper = now.addSecs(300);
  while (!file.atEnd()) {
    const auto line = file.readLine();
    const auto time = QDateTime::fromString(QString::fromLatin1(line.left(24)), Qt::ISODateWithMs);
    if (time.isValid() && time >= cutoff && time <= upper && line.endsWith('\n')) rows += line;
  }
  return file.error() == QFile::NoError;
}

bool ErrorLog::save(const QByteArray &rows) const {
  QSaveFile file(path);
  return file.open(QIODevice::WriteOnly) && file.write(rows) == rows.size() && file.commit();
}

void ErrorLog::record(const QString &component, const QString &message, QDateTime now) {
  thread_local bool inRecord = false;
  if (inRecord) return;
  inRecord = true;
  struct Guard {
    bool &flag;
    ~Guard() { flag = false; }
  } guard{inRecord};

  QMutexLocker lock(&mutex);
  const QString cleanComp = component.trimmed().isEmpty() ? QStringLiteral("app") : component.trimmed().left(32);
  const QString cleanMsg = sanitize(message);
  const QString key = cleanComp + QStringLiteral(" | ") + cleanMsg;
  const auto ms = now.toMSecsSinceEpoch();
  recent.removeIf([ms](auto entry) { return entry.value() <= ms - 60000 || entry.value() > ms; });
  if (recent.contains(key) || recent.size() >= 40) return;
  recent.insert(key, ms);

  QByteArray rows;
  if (!readRecent(rows, now)) return;
  rows += now.toUTC().toString(Qt::ISODateWithMs).toLatin1() + " " SILLYPLAYER_VERSION " | " +
          key.left(360).toUtf8() + '\n';
  if (rows.size() > maxBytes) rows = trimToBudgetKeepingTail(rows, maxBytes);
  save(rows);
}

void ErrorLog::clean(QDateTime now) {
  QMutexLocker lock(&mutex);
  QByteArray rows;
  if (!readRecent(rows, now)) return;
  if (rows.isEmpty()) QFile::remove(path);
  else if (QFile(path).size() != rows.size()) save(rows);
  CrashHandler::cleanOldArtifacts(now);
}

bool ErrorLog::exportTo(const QString &destination,
                        const QStringList &diagnostics,
                        const QString &crashReport,
                        const QStringList &breadcrumbs) const {
  QMutexLocker lock(&mutex);
  const QDateTime now = QDateTime::currentDateTimeUtc();
  QByteArray rows;
  if (!readRecent(rows, now)) return false;

  QByteArray prefix = "SillyPlayer " SILLYPLAYER_VERSION " | " + QSysInfo::prettyProductName().toUtf8() +
      " (" + QSysInfo::kernelType().toUtf8() + " " + QSysInfo::kernelVersion().toUtf8() +
      ") | Qt " + qVersion() + " | " + QSysInfo::currentCpuArchitecture().toUtf8() + "\n";

  if (!diagnostics.isEmpty()) {
    prefix += "--- Runtime Diagnostics ---\n";
    for (const auto &line : diagnostics) {
      if (!line.trimmed().isEmpty()) prefix += line.trimmed().toUtf8() + '\n';
    }
  }

  const QString trimmedCrash = crashReport.trimmed();
  if (!trimmedCrash.isEmpty()) {
    QByteArray crashBytes = trimmedCrash.toUtf8();
    if (crashBytes.size() > maxCrashSectionBytes)
      crashBytes = crashBytes.left(maxCrashSectionBytes) + "\n...(truncated)";
    prefix += "--- Last Crash Report ---\n" + crashBytes + '\n';
  }

  if (!breadcrumbs.isEmpty()) {
    QByteArray crumbBytes;
    for (const auto &b : breadcrumbs) crumbBytes += b.toUtf8() + '\n';
    if (crumbBytes.size() > maxBreadcrumbSectionBytes)
      crumbBytes = trimToBudgetKeepingTail(crumbBytes, maxBreadcrumbSectionBytes);
    prefix += "--- Recent Activity ---\n" + crumbBytes;
  }

  prefix += "--- Recent Errors (last 7 days) ---\nUTC | version | component | error\n";
  if (rows.isEmpty()) rows = "No recent errors recorded.\n";

  const int remaining = maxBytes - prefix.size();
  QByteArray finalRows = remaining > 0 ? trimToBudgetKeepingTail(rows, remaining) : QByteArray();
  const QByteArray payload = prefix + finalRows;
  QSaveFile file(destination);
  return file.open(QIODevice::WriteOnly) && file.write(payload) == payload.size() && file.commit();
}
