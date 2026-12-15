#include "fontmanager.h"
#include <QApplication>
#include <QCryptographicHash>
#include <QDesktopServices>
#include <QDir>
#include <QFile>
#include <QFileDialog>
#include <QFileInfo>
#include <QFont>
#include <QFontDatabase>
#include <QRegularExpression>
#include <QSet>
#include <QUrl>
#include <algorithm>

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
  scanCustomFonts();
  apply();
}

FontManager::~FontManager() {
  for (const auto &e : m_custom)
    if (e.fontId >= 0) QFontDatabase::removeApplicationFont(e.fontId);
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
    QFont f = QApplication::font();
    f.setFamily(m_activeFamily);
    QApplication::setFont(f);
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
