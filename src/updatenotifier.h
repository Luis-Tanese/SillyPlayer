#pragma once
#include <QDesktopServices>
#include <QHash>
#include <QObject>
#include <QPointer>
#include <QString>
#include <QSystemTrayIcon>
#include <QUrl>
#include <memory>
#ifdef Q_OS_LINUX
#include <QDBusConnection>
#include <QDBusMessage>
#include <QDBusPendingCallWatcher>
#include <QDBusPendingReply>
#include <QVariantMap>
#endif
#ifdef Q_OS_WIN
#include <QProcess>
#include <QTimer>
#include <windows.h>
#endif

class UpdateNotifier : public QObject {
  Q_OBJECT
public:
  explicit UpdateNotifier(QObject *parent = nullptr) : QObject(parent) {
#ifdef Q_OS_LINUX
    auto bus = QDBusConnection::sessionBus();
    bus.connect(QStringLiteral("org.freedesktop.Notifications"),
                QStringLiteral("/org/freedesktop/Notifications"),
                QStringLiteral("org.freedesktop.Notifications"),
                QStringLiteral("ActionInvoked"), this,
                SLOT(onActionInvoked(quint32,QString)));
    bus.connect(QStringLiteral("org.freedesktop.Notifications"),
                QStringLiteral("/org/freedesktop/Notifications"),
                QStringLiteral("org.freedesktop.Notifications"),
                QStringLiteral("NotificationClosed"), this,
                SLOT(onNotificationClosed(quint32,quint32)));
#endif
  }

  static bool isAllowedReleaseUrl(const QString &url) {
    const QUrl u(url.trimmed());
    return u.isValid() && u.scheme() == QLatin1String("https") &&
           u.host().compare(QLatin1String("github.com"), Qt::CaseInsensitive) == 0 &&
           u.userInfo().isEmpty() && u.path().startsWith(QLatin1String("/Luis-Tanese/SillyPlayer/"));
  }

  static QString escapeXml(const QString &text) {
    QString out;
    out.reserve(text.size() + 16);
    for (QChar ch : text) {
      if (ch == QLatin1Char('&')) out += QLatin1String("&amp;");
      else if (ch == QLatin1Char('<')) out += QLatin1String("&lt;");
      else if (ch == QLatin1Char('>')) out += QLatin1String("&gt;");
      else if (ch == QLatin1Char('"')) out += QLatin1String("&quot;");
      else if (ch == QLatin1Char('\'')) out += QLatin1String("&apos;");
      else out += ch;
    }
    return out;
  }

  static QString buildWindowsToastXml(const QString &title, const QString &body,
                                      const QString &downloadLabel, const QString &url) {
    // omit root launch attributes so clicking or dismissing the body does nothing; only the button opens the link
    return QStringLiteral(
               "<toast>"
               "<visual><binding template=\"ToastGeneric\">"
               "<text>%1</text>"
               "<text>%2</text>"
               "</binding></visual>"
               "<actions>"
               "<action content=\"%3\" activationType=\"protocol\" arguments=\"%4\"/>"
               "</actions>"
               "</toast>")
        .arg(escapeXml(title), escapeXml(body), escapeXml(downloadLabel), escapeXml(url));
  }

  void notify(const QString &url, const QString &title, const QString &body,
              const QString &downloadLabel, QSystemTrayIcon *tray, bool trayAvailable) {
    if (!isAllowedReleaseUrl(url)) return;
#ifdef Q_OS_LINUX
    // omit the default action key so clicking the notification body never redirects; only the download button opens github
    QDBusMessage call = QDBusMessage::createMethodCall(
        QStringLiteral("org.freedesktop.Notifications"),
        QStringLiteral("/org/freedesktop/Notifications"),
        QStringLiteral("org.freedesktop.Notifications"),
        QStringLiteral("Notify"));
    QVariantMap hints;
    hints.insert(QStringLiteral("desktop-entry"), QStringLiteral("sillyplayer"));
    call << QStringLiteral("SillyPlayer")
         << quint32(0)
         << QStringLiteral("sillyplayer")
         << title
         << body
         << QStringList{QStringLiteral("download"), downloadLabel}
         << hints
         << qint32(10000);
    auto *watcher = new QDBusPendingCallWatcher(QDBusConnection::sessionBus().asyncCall(call), this);
    QPointer<QSystemTrayIcon> safeTray(tray);
    connect(watcher, &QDBusPendingCallWatcher::finished, this,
            [this, watcher, url, title, body, safeTray, trayAvailable] {
              const QDBusPendingReply<quint32> reply = *watcher;
              watcher->deleteLater();
              if (reply.isValid() && reply.value() > 0) {
                if (pendingUrls.size() >= 8) pendingUrls.clear();
                pendingUrls.insert(reply.value(), url);
              } else if (safeTray && trayAvailable) {
                // passive tray fallback with no click redirect
                safeTray->showMessage(title, body, QSystemTrayIcon::Information, 8000);
              }
            });
#elif defined(Q_OS_WIN)
    const QString xmlB64 = QString::fromLatin1(buildWindowsToastXml(title, body, downloadLabel, url).toUtf8().toBase64());
    const QString script = QStringLiteral(
        "$ErrorActionPreference = 'Stop'\n"
        "[Windows.UI.Notifications.ToastNotificationManager, Windows.UI.Notifications, ContentType = WindowsRuntime] | Out-Null\n"
        "[Windows.Data.Xml.Dom.XmlDocument, Windows.Data.Xml.Dom.XmlDocument, ContentType = WindowsRuntime] | Out-Null\n"
        "$xml = New-Object Windows.Data.Xml.Dom.XmlDocument\n"
        "$xml.LoadXml([System.Text.Encoding]::UTF8.GetString([System.Convert]::FromBase64String('%1')))\n"
        "$toast = New-Object Windows.UI.Notifications.ToastNotification $xml\n"
        "$appId = 'SillyPlayer'\n"
        "try {\n"
        "  $reg = 'HKCU:\\Software\\Classes\\AppUserModelId\\SillyPlayer'\n"
        "  if (-not (Test-Path $reg)) { New-Item -Path $reg -Force | Out-Null }\n"
        "  Set-ItemProperty -Path $reg -Name DisplayName -Value 'SillyPlayer' -Force\n"
        "} catch {\n"
        "  $appId = '{1AC14E77-02E7-4E5D-B744-2EB1AE5198B7}\\WindowsPowerShell\\v1.0\\powershell.exe'\n"
        "}\n"
        "[Windows.UI.Notifications.ToastNotificationManager]::CreateToastNotifier($appId).Show($toast)\n")
        .arg(xmlB64);
    QByteArray utf16;
    utf16.reserve(script.size() * 2);
    for (QChar ch : script) {
      const ushort codeUnit = ch.unicode();
      utf16.append(static_cast<char>(codeUnit & 0xFF));
      utf16.append(static_cast<char>((codeUnit >> 8) & 0xFF));
    }
    const QString encoded = QString::fromLatin1(utf16.toBase64());
    auto *proc = new QProcess(this);
    proc->setCreateProcessArgumentsModifier([](QProcess::CreateProcessArguments *args) {
      args->flags |= CREATE_NO_WINDOW;
    });
    QPointer<QSystemTrayIcon> safeTray(tray);
    auto sent = std::make_shared<bool>(false);
    auto fallback = [safeTray, trayAvailable, title, body, sent]() {
      if (*sent) return;
      *sent = true;
      if (safeTray && trayAvailable)
        safeTray->showMessage(title, body, QSystemTrayIcon::Information, 8000);
    };
    connect(proc, &QProcess::errorOccurred, this, [proc, fallback](QProcess::ProcessError) {
      fallback();
      proc->deleteLater();
    });
    connect(proc, qOverload<int, QProcess::ExitStatus>(&QProcess::finished), this,
            [proc, fallback](int code, QProcess::ExitStatus status) {
              if (code != 0 || status != QProcess::NormalExit) fallback();
              proc->deleteLater();
            });
    auto *timeout = new QTimer(proc);
    timeout->setSingleShot(true);
    connect(timeout, &QTimer::timeout, proc, [proc, fallback] {
      if (proc->state() != QProcess::NotRunning) proc->kill();
      fallback();
    });
    timeout->start(12000);
    proc->start(QStringLiteral("powershell.exe"),
                {QStringLiteral("-NoProfile"), QStringLiteral("-NonInteractive"),
                 QStringLiteral("-WindowStyle"), QStringLiteral("Hidden"),
                 QStringLiteral("-EncodedCommand"), encoded});
#else
    Q_UNUSED(downloadLabel);
    if (tray && trayAvailable)
      tray->showMessage(title, body, QSystemTrayIcon::Information, 8000);
#endif
  }

#ifdef Q_OS_LINUX
private slots:
  void onActionInvoked(quint32 id, const QString &actionKey) {
    if (actionKey != QLatin1String("download")) return;
    const QString target = pendingUrls.take(id);
    if (isAllowedReleaseUrl(target))
      QDesktopServices::openUrl(QUrl(target));
  }

  void onNotificationClosed(quint32 id, quint32) {
    pendingUrls.remove(id);
  }
#endif

private:
#ifdef Q_OS_LINUX
  QHash<quint32, QString> pendingUrls;
#endif
};
