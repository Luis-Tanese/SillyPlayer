#include "app.h"
#include "artworknetwork.h"
#include "crashhandler.h"
#include "memorytrim.h"
#include "roundedart.h"
#ifdef Q_OS_LINUX
#include "mpris.h"
#endif
#include "stablemodel.h"
#include "updatenotifier.h"
#include "windowchrome.h"
#include "windowsmedia.h"
#include <QApplication>
#include <QCommandLineParser>
#include <QCryptographicHash>
#include <QDesktopServices>
#include <QDir>
#include <QElapsedTimer>
#include <QImageReader>
#include <QLocalServer>
#include <QLocalSocket>
#include <QLockFile>
#include <QMenu>
#include <QPixmapCache>
#include <QPointer>
#include <QQmlApplicationEngine>
#include <QQmlContext>
#include <QQmlError>
#include <QQuickItem>
#include <QQuickStyle>
#include <QQuickWindow>
#include <QScreen>
#include <QSurfaceFormat>
#include <QStandardPaths>
#include <QSystemTrayIcon>
#include <QThread>
#include <QThreadPool>
#include <QTimer>
#include <atomic>
#include <clocale>
#include <cstdio>
#include <memory>
#include "windowlifecycle.h"
#include "windowactivation.h"
#include <cstdlib>

namespace {
QtMessageHandler gPrevQtHandler = nullptr;

void sillyQtMessageHandler(QtMsgType type, const QMessageLogContext &ctx, const QString &message) {
  const bool echoStderr = qEnvironmentVariableIsSet("SILLYPLAYER_TEST_LOG") || type == QtFatalMsg;
  if (echoStderr) {
    const auto bytes = message.toUtf8();
    std::fprintf(stderr, "%s\n", bytes.constData());
    std::fflush(stderr);
  }
  if (type == QtWarningMsg || type == QtCriticalMsg || type == QtFatalMsg) {
    QString detail;
    if (ctx.category && ctx.category[0] != '\0' && std::strcmp(ctx.category, "default") != 0)
      detail += QStringLiteral("[") + QString::fromLatin1(ctx.category) + QStringLiteral("] ");
    if (ctx.file && ctx.file[0] != '\0') {
      const QString file = QFileInfo(QString::fromUtf8(ctx.file)).fileName();
      if (!file.isEmpty()) detail += file + QStringLiteral(":") + QString::number(ctx.line) + QStringLiteral(" ");
    }
    detail += message;
    if (type == QtFatalMsg) {
      CrashHandler::recordFatal("qt.fatal", detail);
      std::abort();
    }
    const QString comp = (type == QtCriticalMsg) ? QStringLiteral("qt.crit") : QStringLiteral("qt.warn");
    ErrorLog::recordActive(comp, detail);
    if (type == QtCriticalMsg) CrashHandler::breadcrumb("qt.crit", detail);
  } else if (gPrevQtHandler && !echoStderr) {
    gPrevQtHandler(type, ctx, message);
  }
}

QString windowStateName(Qt::WindowStates st) {
  if (st.testFlag(Qt::WindowFullScreen)) return QStringLiteral("FullScreen");
  if (st.testFlag(Qt::WindowMaximized)) return QStringLiteral("Maximized");
  if (st.testFlag(Qt::WindowMinimized)) return QStringLiteral("Minimized");
  return QStringLiteral("Windowed");
}
} // namespace

int main(int argc, char **argv) {
  MemoryTrim::configureAllocator();
  QElapsedTimer startup;
  startup.start();
  // pure 2d ui: default to qt quick's dirty-rect software renderer so gpu/gl driver stacks (~100+ mib) are never loaded
  // opt-in hardware gpu remains available via SILLYPLAYER_HARDWARE_GPU=1 or QT_QUICK_BACKEND
  const QByteArray requestedBackend = qgetenv("QT_QUICK_BACKEND").trimmed().toLower();
  const bool wantHardwareGpu =
      qEnvironmentVariableIsSet("SILLYPLAYER_HARDWARE_GPU") ||
      (!requestedBackend.isEmpty() && requestedBackend != "software");
  if (!wantHardwareGpu) {
    QQuickWindow::setGraphicsApi(QSGRendererInterface::Software);
  }
#ifdef Q_OS_LINUX
  // request an alpha buffer on linux so rounded frameless corners render cleanly on x11 and wayland
  QSurfaceFormat windowFormat = QSurfaceFormat::defaultFormat();
  windowFormat.setAlphaBufferSize(8);
  QSurfaceFormat::setDefaultFormat(windowFormat);
  if (qEnvironmentVariableIsEmpty("QT_QPA_PLATFORM") &&
      (!qEnvironmentVariableIsEmpty("WAYLAND_DISPLAY") || qEnvironmentVariable("XDG_SESSION_TYPE") == "wayland"))
    qputenv("QT_QPA_PLATFORM", "wayland;xcb");
#endif
#ifdef Q_OS_WIN
  if (qEnvironmentVariableIsSet("SILLYPLAYER_TEST_LOG")) {
    qInstallMessageHandler([](QtMsgType, const QMessageLogContext &, const QString &message) {
      const auto bytes = message.toUtf8();
      std::fprintf(stderr, "%s\n", bytes.constData());
      std::fflush(stderr);
    });
    qInfo("Startup: creating QApplication");
  }
#endif
  QApplication application(argc, argv);
#ifdef Q_OS_WIN
  if (qEnvironmentVariableIsSet("SILLYPLAYER_TEST_LOG")) qInfo("Startup: QApplication ready");
#endif
  // QApplication adopts the user's locale, libmpv requires C numeric parsing so reset this category before starting either player or any worker threads
  std::setlocale(LC_NUMERIC, "C");
  application.setQuitOnLastWindowClosed(false);
  application.setApplicationName("SillyPlayer");
  application.setDesktopFileName("sillyplayer");
  application.setOrganizationName("SillyPlayer");
  application.setApplicationVersion(SILLYPLAYER_VERSION);
  // keep QML disk cache mmap'd read-only for low heap RAM while wiping stale bytecode on upgrades or rebuilds
  {
    const QFileInfo exeInfo(QCoreApplication::applicationFilePath());
    const QByteArray stamp = QStringLiteral("%1|%2|%3|%4")
                                 .arg(QStringLiteral(SILLYPLAYER_VERSION), QString::fromLatin1(qVersion()))
                                 .arg(exeInfo.size())
                                 .arg(exeInfo.lastModified().toMSecsSinceEpoch())
                                 .toUtf8();
    const QString cacheDir = QStandardPaths::writableLocation(QStandardPaths::CacheLocation) + "/qmlcache";
    const QString stampPath = cacheDir + "/.sillyplayer-stamp";
    QFile sf(stampPath);
    const QByteArray existing = sf.open(QIODevice::ReadOnly) ? sf.readAll() : QByteArray();
    sf.close();
    if (existing != stamp) {
      QDir(cacheDir).removeRecursively();
      QDir().mkpath(cacheDir);
      if (sf.open(QIODevice::WriteOnly | QIODevice::Truncate)) sf.write(stamp);
    }
  }
  QPixmapCache::setCacheLimit(1024);
  QThreadPool::globalInstance()->setMaxThreadCount(
      std::min(2, std::max(1, QThread::idealThreadCount())));
  QThreadPool::globalInstance()->setExpiryTimeout(5000);
  // decode brand logo at 128x128 (never 1024x1024 = 4 mib) and keep taskbar/window sizes crisp
  QIcon appIcon;
  QImageReader logoReader(":/assets/brand/silly-cat.png");
  logoReader.setScaledSize(QSize(128, 128));
  const QImage brandLogo = logoReader.read();
  if (!brandLogo.isNull()) {
    for (const int size : {16, 20, 24, 32, 48, 64, 128}) {
      appIcon.addPixmap(QPixmap::fromImage(
          size == 128 ? brandLogo
                      : brandLogo.scaled(size, size, Qt::KeepAspectRatio, Qt::SmoothTransformation)));
    }
  }
  application.setWindowIcon(appIcon);
  QCommandLineParser parser;
  parser.setApplicationDescription(
      "Local-first desktop music player and media browser");
  parser.addHelpOption();
  parser.addVersionOption();
  parser.addOptions(
      {{"portable", "Store user data beside the executable"},
       {"benchmark", "Print elapsed time to the first rendered frame"},
       {"data-dir", "Override user data location (testing/portable use)",
        "path"},
       {"quit-after", "Exit after N milliseconds (smoke testing)",
        "milliseconds"},
       {"screenshot", "Save window screenshot before timed exit", "path"},
       {"import-folder", "Register a music folder", "path"},
       {"test-play", "Play a local test file without adding it to the library",
        "path"},
       {"test-video", "Play local test media in the YouTube audio player",
        "path"},
       {"youtube", "Open a YouTube URL in the integrated player", "url"}});
  parser.process(application);
  QString data = parser.value("data-dir");
  if (data.isEmpty())
    data =
        parser.isSet("portable")
            ? application.applicationDirPath() + "/data"
            : QStandardPaths::writableLocation(QStandardPaths::AppDataLocation);
  if (!QDir().mkpath(data) || !QFileInfo(data).isWritable()) {
    fprintf(stderr, "Cannot write application data directory\n");
    return 1;
  }
  QString cache = data + "/cache";
  QDir().mkpath(cache);
  QString socketName =
      "sillyplayer-" + QString(QCryptographicHash::hash(
                                   QFileInfo(data).absoluteFilePath().toUtf8(),
                                   QCryptographicHash::Sha256)
                                   .toHex()
                                   .left(20));
  QLockFile lock(data + "/instance.lock");
  if (!lock.tryLock(100)) {
    QLocalSocket socket;
    socket.connectToServer(socketName);
    if (socket.waitForConnected(1500)) {
      socket.write("restore");
      socket.waitForBytesWritten(1000);
      return 0;
    }
    fprintf(stderr, "Another instance owns this data directory\n");
    return 1;
  }
  QLocalServer::removeServer(socketName);
  QLocalServer server;
  server.listen(socketName);
  const QString graphicsLabel = wantHardwareGpu
      ? (!requestedBackend.isEmpty() ? QString::fromLatin1(requestedBackend) : QStringLiteral("Hardware GPU"))
      : QStringLiteral("Software");
  CrashHandler::install(data, graphicsLabel);
  gPrevQtHandler = qInstallMessageHandler(&sillyQtMessageHandler);
  CrashHandler::breadcrumb("startup",
                           QString("graphics=%1 platform=%2 portable=%3")
                               .arg(graphicsLabel, QGuiApplication::platformName())
                               .arg(parser.isSet("portable") ? 1 : 0));
  try {
#ifdef Q_OS_WIN
    if (parser.isSet("benchmark")) qInfo("Startup: opening library");
#endif
    Store store(data + "/library.sqlite3");
    App app(&store, cache);
    ErrorLog::setActive(app.errorLogger());
    struct ActiveLogGuard {
      ~ActiveLogGuard() { ErrorLog::setActive(nullptr); }
    } activeLogGuard;
    CrashHandler::beginSession(app.errorLogger(), graphicsLabel);
    application.installNativeEventFilter(&app.hotkeys);
    struct HotkeysFilterGuard {
      QApplication &appObj;
      QAbstractNativeEventFilter *filter;
      ~HotkeysFilterGuard() { appObj.removeNativeEventFilter(filter); }
    } hotkeysFilterGuard{application, &app.hotkeys};
#ifdef Q_OS_WIN
    if (parser.isSet("benchmark")) qInfo("Startup: playback and library ready");
#endif
#ifdef Q_OS_WIN
    WindowsInstallLock installLock;
    WindowsMediaKeys mediaKeys(&app);
    application.installNativeEventFilter(&mediaKeys);
    struct MediaFilterGuard {
      QApplication &appObj;
      QAbstractNativeEventFilter *filter;
      ~MediaFilterGuard() { appObj.removeNativeEventFilter(filter); }
    } mediaFilterGuard{application, &mediaKeys};
#endif
    QQuickStyle::setStyle("Basic");
    qmlRegisterType<StableModel>("SillyPlayer", 1, 0, "StableListModel");
    qmlRegisterUncreatableType<Player>("SillyPlayer", 1, 0, "MediaBackend",
                                       "Provided by application");
    ArtworkNetworkFactory artworkNetwork(cache + "/remote-art");
    // guard timer lifetime with an atomic flag so async image threads never dereference QPointer across threads
    auto idleTrimAlive = std::make_shared<std::atomic<bool>>(true);
    QTimer idleTrimTimer;
    idleTrimTimer.setSingleShot(true);
    idleTrimTimer.setInterval(900);
    QObject::connect(&idleTrimTimer, &QTimer::timeout, &app, [&app] { app.trimMemory(false); });
    struct IdleTrimGuard {
      std::shared_ptr<std::atomic<bool>> alive;
      ~IdleTrimGuard() { alive->store(false, std::memory_order_release); }
    } idleTrimGuard{idleTrimAlive};
    QQmlApplicationEngine engine;
    QObject::connect(&engine, &QQmlApplicationEngine::warnings, &app, [&app](const QList<QQmlError> &warnings) {
      for (const auto &w : warnings) {
        const QString msg = w.toString();
        app.errorLogger()->record("qml", msg);
        CrashHandler::breadcrumb("qml", msg);
      }
    });
    engine.setNetworkAccessManagerFactory(&artworkNetwork);
    QTimer *idleTrimRaw = &idleTrimTimer;
    engine.addImageProvider("art", new RoundedArtProvider([idleTrimAlive, idleTrimRaw] {
      if (idleTrimAlive->load(std::memory_order_acquire))
        QMetaObject::invokeMethod(idleTrimRaw, qOverload<>(&QTimer::start), Qt::QueuedConnection);
    }));
    // explicitly mark C++ singletons as CppOwnership so Qt 6.4 GC can never sweep live backend objects
    for (QObject *owned : QList<QObject *>{&app, &app.i18n, &app.library, &app.music, &app.youtube,
                                           &app.online, &app.catalogue, &app.lyrics, &app.sync,
                                           &app.fonts, &app.scrobbler, &app.hotkeys, &app.backup,
                                           &app.recovery, &app.libraryTools, &app.discord,
                                           &app.sleepTimer, &app.autoEq, &app.listening}) {
      QQmlEngine::setObjectOwnership(owned, QQmlEngine::CppOwnership);
    }
    engine.rootContext()->setContextProperty("artProviderReady", true);
    engine.rootContext()->setContextProperty("app", &app);
    engine.rootContext()->setContextProperty("i18n", &app.i18n);
    engine.rootContext()->setContextProperty("library", &app.library);
    engine.rootContext()->setContextProperty("music", &app.music);
    engine.rootContext()->setContextProperty("youtubePlayer", &app.youtube);
    engine.rootContext()->setContextProperty("online", &app.online);
    engine.rootContext()->setContextProperty("catalogue", &app.catalogue);
    engine.rootContext()->setContextProperty("lyrics", &app.lyrics);
    bool trayAvailable = QSystemTrayIcon::isSystemTrayAvailable();
    engine.rootContext()->setContextProperty("trayAvailable", trayAvailable);
#ifdef Q_OS_WIN
    if (parser.isSet("benchmark")) qInfo("Startup: loading interface");
#endif
    engine.load(QUrl("qrc:/qml/Main.qml"));
    if (engine.rootObjects().isEmpty()) {
      CrashHandler::recordFatal("startup", "QML root object failed to load");
      CrashHandler::endSession();
      return 1;
    }
    auto window = qobject_cast<QQuickWindow *>(engine.rootObjects().first());
    if (!window) {
      CrashHandler::recordFatal("startup", "QML root object is not a QQuickWindow");
      CrashHandler::endSession();
      return 1;
    }
    QPointer<QQuickWindow> windowPtr(window);
    app.setWindowDiagnosticsProvider([windowPtr, portable = parser.isSet("portable")]() {
      QStringList lines;
      lines << QString("Platform: %1 | Portable: %2")
                   .arg(QGuiApplication::platformName(), portable ? QStringLiteral("yes") : QStringLiteral("no"));
      QStringList screens;
      for (auto *scr : QGuiApplication::screens()) {
        if (!scr) continue;
        const QSize sz = scr->size();
        screens << QString("%1x%2@%3x").arg(sz.width()).arg(sz.height()).arg(scr->devicePixelRatio(), 0, 'f', 2);
      }
      lines << QString("Screens: %1 (%2)").arg(screens.size()).arg(screens.join(", "));
      if (windowPtr) {
        QString winLine = QString("Window: %1x%2 (%3) visible=%4 exposed=%5 active=%6 dpr=%7 page=%8 expanded=%9 modal=%10")
                              .arg(windowPtr->width())
                              .arg(windowPtr->height())
                              .arg(windowStateName(windowPtr->windowStates()))
                              .arg(windowPtr->isVisible() ? 1 : 0)
                              .arg(windowPtr->isExposed() ? 1 : 0)
                              .arg(windowPtr->isActive() ? 1 : 0)
                              .arg(windowPtr->devicePixelRatio(), 0, 'f', 2)
                              .arg(windowPtr->property("page").toString())
                              .arg(windowPtr->property("expanded").toBool() ? 1 : 0)
                              .arg(windowPtr->property("modalActive").toBool() ? 1 : 0);
        if (auto *bar = windowPtr->findChild<QQuickItem *>("compactPlayer")) {
          winLine += QString(" | playerBar=vis:%1,h:%2,y:%3")
                         .arg(bar->isVisible() ? 1 : 0)
                         .arg(int(std::lround(bar->height())))
                         .arg(int(std::lround(bar->y())));
        }
        if (auto *exp = windowPtr->findChild<QObject *>("expandedPlayerLoader")) {
          winLine += QString(" | expandedLoader=st:%1,item:%2")
                         .arg(exp->property("status").toInt())
                         .arg(exp->property("item").value<QObject *>() ? 1 : 0);
        }
        lines << winLine;
      }
      return lines;
    });
    QObject::connect(window, &QWindow::windowStateChanged, &app, [windowPtr](Qt::WindowStates st) {
      if (!windowPtr) return;
      CrashHandler::breadcrumb("window", QString("state=%1 %2x%3 dpr=%4")
                                             .arg(windowStateName(st))
                                             .arg(windowPtr->width())
                                             .arg(windowPtr->height())
                                             .arg(windowPtr->devicePixelRatio(), 0, 'f', 2));
    });
    QObject::connect(window, &QWindow::visibleChanged, &app, [windowPtr](bool vis) {
      if (!windowPtr) return;
      CrashHandler::breadcrumb("window", QString("visible=%1 state=%2")
                                             .arg(vis ? 1 : 0)
                                             .arg(windowStateName(windowPtr->windowStates())));
    });
#ifdef Q_OS_WIN
    WindowsChromeFilter windowsChrome(window, [&app] { app.fonts.refreshSystemScale(); });
    application.installNativeEventFilter(&windowsChrome);
    struct ChromeFilterGuard {
      QApplication &appObj;
      QAbstractNativeEventFilter *filter;
      ~ChromeFilterGuard() { appObj.removeNativeEventFilter(filter); }
    } chromeFilterGuard{application, &windowsChrome};
    windowsChrome.install();
#endif
    // coalesce GC onto a 150ms timer and drain deferred deletes first so Loader teardowns and releaseResources finish before sweeping
    QTimer gcTimer(&engine);
    gcTimer.setSingleShot(true);
    gcTimer.setInterval(150);
    QObject::connect(&gcTimer, &QTimer::timeout, &engine, [&engine] {
      QCoreApplication::sendPostedEvents(nullptr, QEvent::DeferredDelete);
      engine.collectGarbage();
    });
    app.setTrimHook([&gcTimer](bool) {
      // never call trimComponentCache while QML objects are alive or Qt 6 can unlink live runtimeStrings and explode
      gcTimer.start();
    });
    new WindowRenderLifecycle(
        window, [&app] { app.trimMemory(true); },
        [&app](bool visible) { app.setUiVisible(visible); });
    QTimer::singleShot(1500, &app, [&app] { app.trimMemory(false); });
    QTimer::singleShot(3000, &app, [&app] { app.trimMemory(false); });
    window->setIcon(appIcon);
    if (parser.isSet("benchmark")) {
      qInfo("Platform: %s", qPrintable(QGuiApplication::platformName()));
      qInfo("Window icon: %d raster sizes", int(appIcon.availableSizes().size()));
    }
    if (parser.isSet("benchmark"))
      QObject::connect(window, &QQuickWindow::frameSwapped, &application,
                       [&startup, first = true]() mutable {
                         if (first) {
                           first = false;
                           qInfo("First frame: %lld ms", startup.elapsed());
                         }
                       });
    auto restore = [window] { activatePlayerWindow(window); };
    QObject::connect(&app, &App::toggleWindowRequested, &application, [window, trayAvailable, restore] {
      if (window->isVisible() && window->isActive() && window->windowState() != Qt::WindowMinimized) {
        if (trayAvailable) window->hide();
        else window->showMinimized();
      } else {
        restore();
      }
    });
#ifdef Q_OS_LINUX
    QObject mediaService;
    auto mediaRoot = new MprisRoot(&mediaService);
    new MprisPlayer(&mediaService, &app);
    QObject::connect(mediaRoot, &MprisRoot::raiseRequested, &application,
                     restore);
    auto bus = QDBusConnection::sessionBus();
    if (bus.registerService("org.mpris.MediaPlayer2.sillyplayer"))
      bus.registerObject("/org/mpris/MediaPlayer2", &mediaService,
                         QDBusConnection::ExportAdaptors);
#endif
    QObject::connect(&server, &QLocalServer::newConnection, &application,
                     [&server, restore] {
                       while (auto socket = server.nextPendingConnection()) {
                         restore();
                         socket->disconnectFromServer();
                         socket->deleteLater();
                       }
                     });
    QMenu menu;
    menu.addAction("Open", restore);
    menu.addAction("Play / Pause", &app, &App::toggle);
    menu.addAction("Previous", &app, &App::previous);
    menu.addAction("Next", &app, &App::next);
    menu.addSeparator();
    menu.addAction("Exit", &application, &QApplication::quit);
    QSystemTrayIcon tray(application.windowIcon());
    tray.setToolTip("SillyPlayer");
    tray.setContextMenu(&menu);
    if (trayAvailable)
      tray.show();
    QObject::connect(&tray, &QSystemTrayIcon::activated, &application,
                     [restore](auto reason) {
                       if (reason == QSystemTrayIcon::Trigger)
                         restore();
                     });
    UpdateNotifier updateNotifier(&application);
    QObject::connect(&app, &App::updateAvailable, &application,
                     [&app, &tray, trayAvailable, &updateNotifier](const QString &version, const QString &url) {
                       const QString title = app.i18n.t("update.available", {{"version", version}});
                       const QString body = app.i18n.t("update.notificationBody", {{"version", version}});
                       const QString button = app.i18n.t("update.download");
                       updateNotifier.notify(url, title, body, button, &tray, trayAvailable);
                     });
    QObject::connect(&application, &QCoreApplication::aboutToQuit, &app,
                     &App::shutdown);
    if (parser.isSet("import-folder"))
      app.library.addFolder(parser.value("import-folder"));
    if (parser.isSet("test-play"))
      QTimer::singleShot(500, &app,
                         [&] { app.music.load(parser.value("test-play")); });
    if (parser.isSet("test-video"))
      QTimer::singleShot(500, &app, [&] {
        window->setProperty("page", "Browse");
        window->setProperty("videoOpen", true);
        app.youtube.load(parser.value("test-video"));
      });
    if (parser.isSet("youtube"))
      QTimer::singleShot(500, &app, [&] {
        window->setProperty("page", "Browse");
        window->setProperty("videoOpen", true);
        app.online.resolve(parser.value("youtube"), true);
      });
    if (parser.isSet("quit-after")) {
      int delay = parser.value("quit-after").toInt();
#ifdef Q_OS_WIN
      if (parser.isSet("benchmark") && parser.isSet("test-play"))
        QTimer::singleShot(std::max(100, delay - 500), &application, [&] {
          qInfo("Playback: position=%.3f duration=%.3f error=%s", app.music.position(),
                app.music.duration(), qPrintable(app.music.error()));
        });
#endif
      if (parser.isSet("screenshot"))
        QTimer::singleShot(std::max(100, delay - 300), &application, [&] {
          window->grabWindow().save(parser.value("screenshot"));
        });
      QTimer::singleShot(delay, &application, &QCoreApplication::quit);
    }
    const int rc = application.exec();
    CrashHandler::endSession();
    return rc;
  } catch (const std::exception &e) {
    CrashHandler::recordFatal("exception", QString::fromUtf8(e.what()));
    fprintf(stderr, "SillyPlayer: %s\n", e.what());
    return 1;
  } catch (...) {
    CrashHandler::recordFatal("exception", "unknown unhandled C++ exception");
    fprintf(stderr, "SillyPlayer: unknown unhandled exception\n");
    return 1;
  }
}
