#include "fontmanager.h"
#include <QApplication>
#include <QCryptographicHash>
#include <QDesktopServices>
#include <QDir>
#include <QEvent>
#include <QFile>
#include <QFileDialog>
#include <QFileInfo>
#include <QFont>
#include <QFontDatabase>
#include <QGuiApplication>
#include <QRegularExpression>
#include <QScreen>
#include <QSet>
#include <QSettings>
#include <QUrl>
#include <algorithm>
#include <cmath>
#ifdef Q_OS_LINUX
#include <QDBusConnection>
#include <QDBusMessage>
#include <X11/Xlib.h>
#undef None
#undef Bool
#undef Status
#endif
#ifdef Q_OS_WIN
#include <windows.h>
#endif

namespace {
bool supportedFontSuffix(const QString &ext) {
  const auto e = ext.toLower();
  return e == "ttf" || e == "otf" || e == "ttc";
}
QByteArray fileSha256(const QString &path) {
  QFile f(path);
  if (!f.open(QIODevice::ReadOnly)) return {};
  QCryptographicHash h(QCryptographicHash::Sha256);
  h.addData(&f);
  return h.result();
}
bool hasValidFontHeader(const QString &path) {
  QFile f(path);
  if (!f.open(QIODevice::ReadOnly)) return false;
  const QByteArray hdr = f.read(4);
  if (hdr.size() < 4) return false;
  const unsigned char *b = reinterpret_cast<const unsigned char *>(hdr.constData());
  const bool ttf = b[0] == 0x00 && b[1] == 0x01 && b[2] == 0x00 && b[3] == 0x00;
  return ttf || hdr == "OTTO" || hdr == "ttcf" || hdr == "true";
}
QString sanitizeFontName(const QString &name) {
  QString out = QFileInfo(name).fileName().replace(QRegularExpression("[^A-Za-z0-9._ -]+"), "_").trimmed();
  return (out.isEmpty() || out == "." || out == "..") ? QString("custom-font.ttf") : out;
}

#ifdef Q_OS_LINUX
QVariant unwrapDbusVariant(QVariant value) {
  for (int i = 0; i < 4 && value.metaType() == QMetaType::fromType<QDBusVariant>(); ++i)
    value = value.value<QDBusVariant>().variant();
  return value;
}

bool readPortalSetting(const QString &ns, const QString &key, QVariant *out) {
  if (!out || !QCoreApplication::instance()) return false;
  auto bus = QDBusConnection::sessionBus();
  if (!bus.isConnected()) return false;
  QDBusMessage msg = QDBusMessage::createMethodCall(
      "org.freedesktop.portal.Desktop", "/org/freedesktop/portal/desktop",
      "org.freedesktop.portal.Settings", "Read");
  msg << ns << key;
  // short timeout so headless/minimal setups without a portal never stall startup
  const QDBusMessage reply = bus.call(msg, QDBus::Block, 300);
  if (reply.type() != QDBusMessage::ReplyMessage || reply.arguments().isEmpty()) return false;
  *out = unwrapDbusVariant(reply.arguments().first());
  return out->isValid();
}

double desktopFontBaselinePt(const QString &fontName) {
  const QString de = qEnvironmentVariable("XDG_CURRENT_DESKTOP").toLower();
  const QString fam = fontName.trimmed().toLower();
  // gnome and ubuntu default to 11pt while cinnamon, kde, xfce, and mate default to 10pt
  if (fam.startsWith("cantarell") || fam.startsWith("adwaita")) return 11.0;
  if (de.contains("gnome") || de.contains("ubuntu") || de.contains("unity") || de.contains("pantheon"))
    return 11.0;
  return 10.0;
}

double readXftDpiScale() {
  if (qEnvironmentVariableIsEmpty("DISPLAY")) return 0.0;
  // skip xft dpi fallback on hidpi screens where qt already scaled logical pixels by devicePixelRatio
  if (auto *screen = QGuiApplication::primaryScreen(); screen && screen->devicePixelRatio() > 1.05) return 0.0;
  Display *dpy = XOpenDisplay(nullptr);
  if (!dpy) return 0.0;
  const char *rm = XResourceManagerString(dpy);
  double dpi = 0.0;
  if (rm) {
    static const QRegularExpression re(R"((?:^|\n)\s*Xft\.dpi\s*:\s*([0-9]+(?:\.[0-9]+)?))");
    const auto m = re.match(QString::fromLatin1(rm));
    if (m.hasMatch()) dpi = m.captured(1).toDouble();
  }
  XCloseDisplay(dpy);
  return (std::isfinite(dpi) && dpi >= 48.0 && dpi <= 384.0) ? (dpi / 96.0) : 0.0;
}
#endif
}

double FontManager::clampFontScale(double raw) {
  if (!std::isfinite(raw) || raw <= 0.0) return 1.0;
  // round to 2 decimals so tiny floating jitter never churns QML bindings
  const double clamped = qBound(0.75, raw, 2.0);
  return std::round(clamped * 100.0) / 100.0;
}

double FontManager::parseFontScaleFromName(const QString &fontSpec, double baselinePt) {
  if (baselinePt <= 0.0) return 1.0;
  const QString trimmed = fontSpec.trimmed();
  if (trimmed.isEmpty()) return 1.0;
  static const QRegularExpression tailNum(R"((\d+(?:\.\d+)?)\s*(?:pt|px)?\s*$)", QRegularExpression::CaseInsensitiveOption);
  const auto m = tailNum.match(trimmed);
  if (!m.hasMatch()) return 1.0;
  const double pt = m.captured(1).toDouble();
  if (!std::isfinite(pt) || pt < 5.0 || pt > 48.0) return 1.0;
  return clampFontScale(pt / baselinePt);
}

double FontManager::parseKdeFontScale(const QString &fontSpec, double baselinePt) {
  if (baselinePt <= 0.0) return 1.0;
  const auto parts = fontSpec.split(',');
  if (parts.size() < 2) return 1.0;
  bool ok = false;
  const double pt = parts[1].trimmed().toDouble(&ok);
  if (!ok || !std::isfinite(pt) || pt < 5.0 || pt > 48.0) return 1.0;
  return clampFontScale(pt / baselinePt);
}

double FontManager::detectSystemFontScale() const {
  const QString overrideRaw = qEnvironmentVariable("SILLYPLAYER_SYSTEM_FONT_SCALE").trimmed();
  if (!overrideRaw.isEmpty()) {
    bool ok = false;
    const double val = overrideRaw.toDouble(&ok);
    if (ok && std::isfinite(val) && val > 0.0) return clampFontScale(val);
  }
#ifdef Q_OS_WIN
  double textScale = 1.0;
  DWORD regVal = 0;
  DWORD regSize = sizeof(regVal);
  // windows 10/11 Settings -> Accessibility -> Text size writes a 100..225 percentage here
  if (RegGetValueW(HKEY_CURRENT_USER, L"Software\\Microsoft\\Accessibility", L"TextScaleFactor",
                   RRF_RT_REG_DWORD, nullptr, &regVal, &regSize) == ERROR_SUCCESS) {
    if (regVal >= 50 && regVal <= 300) textScale = double(regVal) / 100.0;
  }
  double msgScale = 1.0;
  NONCLIENTMETRICSW ncm{};
  ncm.cbSize = sizeof(ncm);
  if (SystemParametersInfoW(SPI_GETNONCLIENTMETRICS, sizeof(ncm), &ncm, 0) && ncm.lfMessageFont.lfHeight != 0) {
    double dpi = 96.0;
    if (HDC hdc = GetDC(nullptr)) {
      const int logY = GetDeviceCaps(hdc, LOGPIXELSY);
      if (logY > 0) dpi = double(logY);
      ReleaseDC(nullptr, hdc);
    }
    const double pt = std::abs(double(ncm.lfMessageFont.lfHeight)) * 72.0 / dpi;
    if (std::isfinite(pt) && pt >= 5.0 && pt <= 36.0) msgScale = pt / 9.0;
  }
  return clampFontScale(textScale * msgScale);
#elif defined(Q_OS_LINUX)
  double portalFactor = 0.0;
  QVariant tsfVar;
  if (readPortalSetting("org.gnome.desktop.interface", "text-scaling-factor", &tsfVar)) {
    bool ok = false;
    const double tsf = tsfVar.toDouble(&ok);
    if (ok && std::isfinite(tsf) && tsf >= 0.5 && tsf <= 3.0) portalFactor = tsf;
  }
  double portalFontRatio = 1.0;
  QVariant fontVar;
  if (readPortalSetting("org.gnome.desktop.interface", "font-name", &fontVar)) {
    const QString name = fontVar.toString().trimmed();
    if (!name.isEmpty()) portalFontRatio = parseFontScaleFromName(name, desktopFontBaselinePt(name));
  }
  if (portalFactor > 0.0) {
    // portal reported an authoritative live value so never fall through to stale kde/gtk config files
    return clampFontScale(portalFactor * portalFontRatio);
  }
  // kde plasma stores its global ui font in ~/.config/kdeglobals and optional forceFontDPI in kcmfonts
  const QString kdeGlobals = QDir::homePath() + "/.config/kdeglobals";
  if (QFileInfo::exists(kdeGlobals)) {
    QSettings kde(kdeGlobals, QSettings::IniFormat);
    const QString kdeFont = kde.value("General/font").toString();
    if (!kdeFont.isEmpty()) {
      const double kdeScale = parseKdeFontScale(kdeFont, 10.0);
      if (std::abs(kdeScale - 1.0) >= 0.01) return kdeScale;
    }
  }
  const QString gtkSettings = QDir::homePath() + "/.config/gtk-3.0/settings.ini";
  if (QFileInfo::exists(gtkSettings)) {
    QSettings gtk(gtkSettings, QSettings::IniFormat);
    const QString gtkFont = gtk.value("Settings/gtk-font-name").toString();
    if (!gtkFont.isEmpty()) {
      const double gtkScale = parseFontScaleFromName(gtkFont, desktopFontBaselinePt(gtkFont));
      if (std::abs(gtkScale - 1.0) >= 0.01) return gtkScale;
    }
  }
  // fallback to Xft.dpi when no portal factor was reported (xfce, i3, openbox, etc.)
  if (portalFactor <= 0.0) {
    const double xft = readXftDpiScale();
    if (xft > 0.0 && std::abs(xft - 1.0) >= 0.01) return clampFontScale(xft);
  }
  return 1.0;
#else
  return 1.0;
#endif
}

QString FontManager::bundledFontDir() {
  QStringList dirs;
  if (qApp) {
    const QString appDir = QCoreApplication::applicationDirPath();
    dirs << appDir + "/assets/fonts" << appDir + "/../assets/fonts" << appDir + "/../../assets/fonts";
  }
  dirs << QDir::currentPath() + "/assets/fonts";
  for (const auto &d : dirs) {
    if (QFileInfo::exists(d + "/NotoSans-Regular.ttf"))
      return QDir::cleanPath(d);
  }
  return {};
}

void FontManager::ensureBundledLoaded() {
  static QString bundledFamily;
  if (!bundledFamily.isEmpty()) {
    m_defaultFamily = bundledFamily;
    return;
  }
  // load bundled fonts from disk paths so Fontconfig/DirectWrite mmap them read-only instead of copying qrc data into heap
  const QString dir = bundledFontDir();
  if (!dir.isEmpty()) {
    for (const auto *name : {"NotoSans-Regular.ttf", "NotoSans-Bold.ttf"}) {
      const QString p = dir + "/" + name;
      if (!QFileInfo::exists(p)) continue;
      const int id = QFontDatabase::addApplicationFont(p);
      if (id >= 0 && bundledFamily.isEmpty())
        bundledFamily = QFontDatabase::applicationFontFamilies(id).value(0);
    }
  }
  if (bundledFamily.isEmpty()) bundledFamily = QStringLiteral("Noto Sans");
  m_defaultFamily = bundledFamily;
}

FontManager::FontManager(Store *store, const QString &dataDir, QObject *parent)
    : QObject(parent), s(store), m_fontsDir(QDir::cleanPath(dataDir + "/fonts")) {
  // capture host OS font once before we override QApplication::setFont
  static QString hostFamily;
  if (hostFamily.isEmpty() && qApp) hostFamily = QApplication::font().family();
  m_systemFamily = hostFamily;
  m_defaultFamily = QStringLiteral("Noto Sans");
  m_followSystemFontSize = s ? s->setting("followSystemFontSize", false).toBool() : false;
  // avoid blocking dbus/x11 queries on startup when followSystemFontSize is off
  m_systemFontScale = (m_followSystemFontSize || !qEnvironmentVariableIsEmpty("SILLYPLAYER_SYSTEM_FONT_SCALE"))
                          ? detectSystemFontScale()
                          : 1.0;
  m_lastScaleCheck.start();
  if (qApp) qApp->installEventFilter(this);
#ifdef Q_OS_LINUX
  // listen for live desktop text scaling updates via xdg desktop portal
  if (QCoreApplication::instance()) {
    auto bus = QDBusConnection::sessionBus();
    if (bus.isConnected()) {
      bus.connect("org.freedesktop.portal.Desktop", "/org/freedesktop/portal/desktop",
                  "org.freedesktop.portal.Settings", "SettingChanged",
                  this, SLOT(onPortalSettingChanged(QString,QString,QDBusVariant)));
    }
  }
#endif
  scanCustomFonts();
  apply();
}

FontManager::~FontManager() {
  if (qApp) qApp->removeEventFilter(this);
  for (const auto &e : m_custom)
    if (e.fontId >= 0) QFontDatabase::removeApplicationFont(e.fontId);
}

bool FontManager::eventFilter(QObject *watched, QEvent *event) {
  if (watched == qApp && event && !m_applyingFont && m_followSystemFontSize) {
    if (event->type() == QEvent::ApplicationFontChange || event->type() == QEvent::ThemeChange) {
      if (!m_lastScaleCheck.isValid() || m_lastScaleCheck.elapsed() >= 500) refreshSystemScale();
    } else if (event->type() == QEvent::ApplicationStateChange &&
               QGuiApplication::applicationState() == Qt::ApplicationActive &&
               (!m_lastScaleCheck.isValid() || m_lastScaleCheck.elapsed() >= 500)) {
      // re-check when returning from os settings so desktops without live portal signals still update
      refreshSystemScale();
    }
  }
  return QObject::eventFilter(watched, event);
}

#ifdef Q_OS_LINUX
void FontManager::onPortalSettingChanged(const QString &ns, const QString &key, const QDBusVariant &) {
  if (m_followSystemFontSize && ns == "org.gnome.desktop.interface" &&
      (key == "text-scaling-factor" || key == "font-name"))
    refreshSystemScale();
}
#endif

void FontManager::setFollowSystemFontSize(bool enabled) {
  if (s) s->setSetting("followSystemFontSize", enabled);
  const double prevEffective = fontScale();
  const bool prevFollow = m_followSystemFontSize;
  m_followSystemFontSize = enabled;
  if (enabled) m_systemFontScale = detectSystemFontScale();
  m_lastScaleCheck.restart();
  if (prevFollow != m_followSystemFontSize || std::abs(prevEffective - fontScale()) >= 0.005)
    emit scaleChanged();
}

void FontManager::refreshSystemScale() {
  m_lastScaleCheck.restart();
  const double detected = detectSystemFontScale();
  if (std::abs(detected - m_systemFontScale) >= 0.005) {
    m_systemFontScale = detected;
    emit scaleChanged();
  }
}

void FontManager::scanCustomFonts() {
  for (const auto &e : m_custom)
    if (e.fontId >= 0) QFontDatabase::removeApplicationFont(e.fontId);
  m_custom.clear();
  QDir dir(m_fontsDir);
  if (!dir.exists()) return;
  for (const auto &fi : dir.entryInfoList(QDir::Files | QDir::Readable, QDir::Name)) {
    if (!supportedFontSuffix(fi.suffix())) continue;
    const int id = QFontDatabase::addApplicationFont(fi.absoluteFilePath());
    if (id < 0) continue;
    const QString fam = QFontDatabase::applicationFontFamilies(id).value(0);
    if (fam.isEmpty()) { QFontDatabase::removeApplicationFont(id); continue; }
    m_custom.insert(fi.fileName(), {fi.fileName(), fi.absoluteFilePath(), fam, id});
  }
}

QString FontManager::selectedId() const {
  const QString saved = s ? s->setting("uiFont", "default").toString().trimmed() : QString("default");
  if (saved.isEmpty() || saved == "default" || saved == "system") return saved.isEmpty() ? QString("default") : saved;
  if (saved.startsWith("custom:")) return m_custom.contains(saved.mid(7)) ? saved : QString("default");
  if (saved.startsWith("family:")) return saved.mid(7).trimmed().isEmpty() ? QString("default") : saved;
  return "family:" + saved;
}

void FontManager::apply() {
  const QString sel = selectedId();
  if (sel == "system") m_activeFamily = m_systemFamily.isEmpty() ? m_defaultFamily : m_systemFamily;
  else if (sel.startsWith("custom:")) m_activeFamily = m_custom.value(sel.mid(7)).family;
  else if (sel.startsWith("family:")) m_activeFamily = sel.mid(7).trimmed();
  else {
    ensureBundledLoaded();
    m_activeFamily = m_defaultFamily;
  }
  if (m_activeFamily.isEmpty()) {
    ensureBundledLoaded();
    m_activeFamily = m_defaultFamily;
  }
  if (qApp) {
    m_applyingFont = true;
    QFont f = QApplication::font();
    f.setFamily(m_activeFamily);
    QApplication::setFont(f);
    m_applyingFont = false;
  }
  ++m_revision;
  emit changed();
}

QVariantList FontManager::customFonts() const {
  auto entries = m_custom.values();
  std::sort(entries.begin(), entries.end(), [](const CustomFont &a, const CustomFont &b) {
    const int c = a.family.compare(b.family, Qt::CaseInsensitive);
    return c != 0 ? c < 0 : a.fileName.compare(b.fileName, Qt::CaseInsensitive) < 0;
  });
  QVariantList out;
  for (const auto &cf : entries)
    out << QVariantMap{{"id", "custom:" + cf.fileName}, {"fileName", cf.fileName}, {"family", cf.family}, {"path", cf.path}};
  return out;
}

QVariantList FontManager::options() const {
  QVariantList out{
      QVariantMap{{"id", "default"}, {"kind", "default"}, {"family", m_defaultFamily}},
      QVariantMap{{"id", "system"}, {"kind", "system"}, {"family", m_systemFamily}},
  };
  QSet<QString> customFams;
  for (const auto &v : customFonts()) {
    auto m = v.toMap();
    m["kind"] = "custom";
    out << m;
    customFams.insert(m["family"].toString().toLower());
  }
  QStringList fams = QFontDatabase::families();
  std::sort(fams.begin(), fams.end(), [](const QString &a, const QString &b) { return a.compare(b, Qt::CaseInsensitive) < 0; });
  fams.removeDuplicates();
  for (const auto &fam : fams)
    if (!fam.trimmed().isEmpty() && !customFams.contains(fam.toLower()))
      out << QVariantMap{{"id", "family:" + fam}, {"kind", "family"}, {"family", fam}};
  return out;
}

void FontManager::selectFont(const QString &selectionId) {
  QString clean = selectionId.trimmed();
  if (clean.isEmpty()) clean = "default";
  else if (clean != "default" && clean != "system" && !clean.startsWith("custom:") && !clean.startsWith("family:")) clean = "family:" + clean;
  if (clean.startsWith("custom:") && !m_custom.contains(clean.mid(7))) clean = "default";
  if (s) s->setSetting("uiFont", clean);
  apply();
}

QVariantMap FontManager::importFontFile(const QString &sourcePath) {
  QString chosen = sourcePath.trimmed();
  if (chosen.isEmpty())
    chosen = QFileDialog::getOpenFileName(nullptr, "Import font file", QDir::homePath(), "Font files (*.ttf *.otf *.ttc);;All files (*)");
  if (chosen.isEmpty()) return {{"ok", false}, {"cancelled", true}};
  QFileInfo fi(chosen);
  if (!fi.isFile()) return {{"ok", false}, {"message", "Selected font file does not exist"}};
  if (!supportedFontSuffix(fi.suffix())) return {{"ok", false}, {"message", "Unsupported font format (use .ttf, .otf, or .ttc)"}};
  if (fi.size() <= 0 || fi.size() > 32 * 1024 * 1024) return {{"ok", false}, {"message", "Font file is empty or exceeds 32 MiB limit"}};
  // check font silly bytes so renamed non-font files get rejected before hitting QFontDatabase
  if (!hasValidFontHeader(fi.absoluteFilePath())) return {{"ok", false}, {"message", "File is not a valid TTF, OTF, or TTC font"}};
  if (!QDir().mkpath(m_fontsDir)) return {{"ok", false}, {"message", "Could not create persistent fonts folder"}};
  const QByteArray incomingHash = fileSha256(fi.absoluteFilePath());
  // reuse an already imported copy if the exact same font file is stored
  for (const auto &ex : m_custom) {
    if (!incomingHash.isEmpty() && fileSha256(ex.path) == incomingHash) {
      const QString id = "custom:" + ex.fileName;
      if (s) s->setSetting("uiFont", id);
      apply();
      return {{"ok", true}, {"id", id}, {"fileName", ex.fileName}, {"family", ex.family}, {"reused", true}};
    }
  }
  const QFileInfo baseFi(sanitizeFontName(fi.fileName()));
  QString destName = baseFi.fileName();
  for (int i = 2; QFileInfo::exists(m_fontsDir + "/" + destName); ++i)
    destName = QString("%1-%2.%3").arg(baseFi.completeBaseName()).arg(i).arg(baseFi.suffix());
  const QString destPath = m_fontsDir + "/" + destName;
  if (!QFile::copy(fi.absoluteFilePath(), destPath))
    return {{"ok", false}, {"message", "Could not copy font file into SillyPlayer fonts folder"}};
  const int loadedId = QFontDatabase::addApplicationFont(destPath);
  const QString fam = loadedId >= 0 ? QFontDatabase::applicationFontFamilies(loadedId).value(0) : QString();
  if (loadedId < 0 || fam.isEmpty()) {
    if (loadedId >= 0) QFontDatabase::removeApplicationFont(loadedId);
    QFile::remove(destPath);
    return {{"ok", false}, {"message", loadedId < 0 ? "Could not load this font file" : "Font file contains no usable font families"}};
  }
  m_custom.insert(destName, {destName, destPath, fam, loadedId});
  const QString selId = "custom:" + destName;
  if (s) s->setSetting("uiFont", selId);
  apply();
  return {{"ok", true}, {"id", selId}, {"fileName", destName}, {"family", fam}};
}

QVariantMap FontManager::removeCustomFont(const QString &fileName) {
  auto it = m_custom.find(QFileInfo(fileName).fileName());
  if (it == m_custom.end()) return {{"ok", false}, {"message", "Custom font not found"}};
  const QString clean = it.key();
  if (it->fontId >= 0) QFontDatabase::removeApplicationFont(it->fontId);
  QFile::remove(it->path);
  m_custom.erase(it);
  if (s && s->setting("uiFont").toString() == "custom:" + clean) s->setSetting("uiFont", "default");
  apply();
  return {{"ok", true}};
}

void FontManager::openFontsFolder() {
  QDir().mkpath(m_fontsDir);
  QDesktopServices::openUrl(QUrl::fromLocalFile(m_fontsDir));
}
