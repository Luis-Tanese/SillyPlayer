#pragma once
#include <QDateTime>
#include <QString>
#include <QStringList>

class ErrorLog;

namespace CrashHandler {

// install native crash, abort, and terminate handlers before creating QML or worker threads
void install(const QString &dataDir, const QString &graphicsBackend);

// detect unclean exit from the previous run and mark this session active
void beginSession(ErrorLog *errorLog, const QString &graphicsBackend);

// clear the active session marker on normal shutdown
void endSession();

// append a short privacy-safe event into the fixed crash-safe breadcrumb ring buffer
void breadcrumb(const char *tag, const QString &detail);

// snapshot recent breadcrumbs for runtime diagnostics and error log export
QStringList recentBreadcrumbs();

// record a fatal Qt or C++ error with stack trace and breadcrumbs before exiting
void recordFatal(const QString &component, const QString &detail);

// return the latest crash report text if it exists and is within the 7-day retention window
QString readLastCrashReport(const QDateTime &now = QDateTime::currentDateTimeUtc());

// return a short summary if a Windows minidump exists beside the error log
QString crashDumpSummary(const QDateTime &now = QDateTime::currentDateTimeUtc());

// remove crash reports and dumps older than 7 days
void cleanOldArtifacts(const QDateTime &now = QDateTime::currentDateTimeUtc());

} // namespace CrashHandler
