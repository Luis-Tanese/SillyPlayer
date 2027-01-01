#include "i18n.h"
#include <QDesktopServices>
#include <QDir>
#include <QFile>
#include <QFileDialog>
#include <QFileInfo>
#include <QJsonArray>
#include <QJsonDocument>
#include <QJsonObject>
#include <QLocale>
#include <QRegularExpression>
#include <QSaveFile>
#include <QSet>
#include <QUrl>

namespace {
QString normalizeTag(const QString &raw) {
  QString tag = raw.trimmed();
  tag.replace('_', '-');
  return tag;
}
} // namespace

I18n::I18n(const QString &customDir, QObject *parent)
    : QObject(parent), m_customDir(customDir) {
  loadCatalogs();
  refreshResolved();
}

void I18n::setCustomDir(const QString &dir) {
  if (m_customDir == dir) return;
  m_customDir = dir;
  reload();
}

void I18n::reload() {
  loadCatalogs();
  refreshResolved();
  ++m_revision;
  emit changed();
}

QVariantMap I18n::importLocaleFile(const QString &sourcePath) {
  if (m_customDir.isEmpty())
    return {{"ok", false}, {"message", "Custom locales directory is not configured"}};
  QString chosen = sourcePath.trimmed();
  if (chosen.isEmpty())
    chosen = QFileDialog::getOpenFileName(nullptr, "Import locale file", QDir::homePath(), "Locale JSON files (*.json);;All files (*)");
  if (chosen.isEmpty()) return {{"ok", false}, {"cancelled", true}};
  QFileInfo fi(chosen);
  if (!fi.isFile()) return {{"ok", false}, {"message", "Selected locale file does not exist"}};
  if (fi.size() <= 0 || fi.size() > 2 * 1024 * 1024)
    return {{"ok", false}, {"message", "Locale file is empty or exceeds 2 MiB limit"}};
  QFile in(fi.absoluteFilePath());
  if (!in.open(QIODevice::ReadOnly))
    return {{"ok", false}, {"message", "Could not read selected locale file"}};
  const QByteArray raw = in.read(2 * 1024 * 1024 + 1);
  if (raw.size() > 2 * 1024 * 1024)
    return {{"ok", false}, {"message", "Locale file exceeds 2 MiB limit"}};
  QJsonParseError err{};
  const auto doc = QJsonDocument::fromJson(raw, &err);
  if (err.error != QJsonParseError::NoError || !doc.isObject())
    return {{"ok", false}, {"message", "Locale file must be a valid JSON object"}};
  const auto obj = doc.object();
  int stringCount = 0;
  for (auto it = obj.begin(); it != obj.end(); ++it) {
    if (it.key() != "_meta" && it.value().isString()) ++stringCount;
  }
  if (stringCount == 0)
    return {{"ok", false}, {"message", "Locale file contains no translation strings"}};
  QString code = normalizeTag(fi.completeBaseName());
  code.remove(QRegularExpression("[^A-Za-z0-9-]"));
  if (code.isEmpty() || code.size() > 32 || code.compare("system", Qt::CaseInsensitive) == 0 ||
      code.compare("languages", Qt::CaseInsensitive) == 0)
    return {{"ok", false}, {"message", "Name the file after a language code, like fr.json or pt-BR.json"}};
  if (!QDir().mkpath(m_customDir))
    return {{"ok", false}, {"message", "Could not create locales folder"}};
  const QString destPath = QDir(m_customDir).filePath(code + ".json");
  QSaveFile out(destPath);
  if (!out.open(QIODevice::WriteOnly | QIODevice::Truncate) || out.write(raw) != raw.size() || !out.commit())
    return {{"ok", false}, {"message", "Could not save locale file"}};
  reload();
  const auto &map = catalogs[code];
  const QString name = map.value("_meta.name", code);
  return {{"ok", true}, {"code", code}, {"name", name}, {"entries", stringCount}};
}

void I18n::openLocalesFolder() {
  if (m_customDir.isEmpty()) return;
  QDir().mkpath(m_customDir);
  QDesktopServices::openUrl(QUrl::fromLocalFile(m_customDir));
}

void I18n::loadCatalogs() {
  catalogs.clear();
  m_languages.clear();
  QSet<QString> knownCodes;

  // load built-in language registry from Qt resources
  QFile regFile(":/i18n/languages.json");
  if (regFile.open(QIODevice::ReadOnly)) {
    const auto doc = QJsonDocument::fromJson(regFile.readAll());
    if (doc.isArray()) {
      for (const auto &v : doc.array()) {
        const auto obj = v.toObject();
        const QString code = normalizeTag(obj.value("code").toString());
        if (code.isEmpty() || knownCodes.contains(code)) continue;
        knownCodes.insert(code);
        m_languages << QVariantMap{
            {"code", code},
            {"name", obj.value("name").toString(code)},
            {"nativeName", obj.value("nativeName").toString(obj.value("name").toString(code))},
            {"custom", false},
        };
        if (code != "system") {
          loadCatalogFile(code, QString(":/i18n/%1.json").arg(code), false);
        }
      }
    }
  }

  if (!knownCodes.contains("system")) {
    knownCodes.insert("system");
    m_languages.prepend(QVariantMap{
        {"code", "system"}, {"name", "System default"}, {"nativeName", "System default"}, {"custom", false}});
  }
  if (!catalogs.contains("en")) {
    loadCatalogFile("en", ":/i18n/en.json", false);
    if (!knownCodes.contains("en")) {
      knownCodes.insert("en");
      m_languages << QVariantMap{{"code", "en"}, {"name", "English"}, {"nativeName", "English"}, {"custom", false}};
    }
  }

  // also load user-supplied community translations from <dataDir>/locales/*.json for live preview
  if (!m_customDir.isEmpty()) {
    QHash<QString, QString> lowerToCanonical;
    for (const auto &c : knownCodes) lowerToCanonical.insert(c.toLower(), c);
    const QDir dir(m_customDir);
    if (dir.exists()) {
      for (const auto &fi : dir.entryInfoList({"*.json"}, QDir::Files, QDir::Name)) {
        const QString rawCode = normalizeTag(fi.completeBaseName());
        const QString low = rawCode.toLower();
        if (rawCode.isEmpty() || low == "system" || low == "languages") continue;
        const QString canonical = lowerToCanonical.value(low, rawCode);
        loadCatalogFile(canonical, fi.absoluteFilePath(), true);
        if (!lowerToCanonical.contains(low)) {
          knownCodes.insert(canonical);
          lowerToCanonical.insert(low, canonical);
          const auto &map = catalogs[canonical];
          const QString name = map.value("_meta.name", canonical);
          const QString nativeName = map.value("_meta.nativeName", name);
          m_languages << QVariantMap{
              {"code", canonical}, {"name", name}, {"nativeName", nativeName}, {"custom", true}};
        }
      }
    }
  }
}

void I18n::loadCatalogFile(const QString &code, const QString &filePath, bool custom) {
  QFile f(filePath);
  if (!f.open(QIODevice::ReadOnly)) return;
  const auto doc = QJsonDocument::fromJson(f.readAll());
  if (!doc.isObject()) return;
  auto &dest = catalogs[code];
  const auto obj = doc.object();
  for (auto it = obj.begin(); it != obj.end(); ++it) {
    if (it.key() == "_meta" && it.value().isObject()) {
      const auto meta = it.value().toObject();
      if (meta.contains("name")) dest["_meta.name"] = meta.value("name").toString();
      if (meta.contains("nativeName")) dest["_meta.nativeName"] = meta.value("nativeName").toString();
      continue;
    }
    if (it.value().isString()) {
      // custom files override matching keys over bundled catalogs
      if (custom || !dest.contains(it.key())) dest[it.key()] = it.value().toString();
    }
  }
}

QString I18n::resolveCode(const QString &requested, const QString &systemLocale,
                          const QStringList &availableCodes) {
  auto findMatch = [&](const QString &raw) -> QString {
    const QString tag = normalizeTag(raw);
    if (tag.isEmpty()) return {};
    for (const auto &c : availableCodes) {
      if (c.compare(tag, Qt::CaseInsensitive) == 0) return c;
    }
    const QString base = tag.section('-', 0, 0);
    if (!base.isEmpty()) {
      for (const auto &c : availableCodes) {
        if (c.compare(base, Qt::CaseInsensitive) == 0) return c;
      }
    }
    return {};
  };
  const QString req = normalizeTag(requested);
  if (!req.isEmpty() && req.compare("system", Qt::CaseInsensitive) != 0) {
    const QString direct = findMatch(req);
    if (!direct.isEmpty()) return direct;
  }
  const QString sys = findMatch(systemLocale);
  if (!sys.isEmpty()) return sys;
  return "en";
}

void I18n::refreshResolved() {
  const QStringList codes = catalogs.keys();
  m_resolved = resolveCode(m_language, QLocale::system().bcp47Name(), codes);
}

void I18n::setLanguage(const QString &code) {
  const QString next = normalizeTag(code).isEmpty() ? QStringLiteral("system") : normalizeTag(code);
  if (m_language == next) return;
  m_language = next;
  refreshResolved();
  ++m_revision;
  emit changed();
}

QString I18n::interpolate(const QString &pattern, const QVariantMap &args) {
  if (args.isEmpty()) return pattern;
  static const QRegularExpression tokenRx(R"(\{([A-Za-z0-9_]+)\})");
  QString out;
  out.reserve(pattern.size() + 32);
  qsizetype last = 0;
  auto it = tokenRx.globalMatch(pattern);
  while (it.hasNext()) {
    const auto m = it.next();
    out += pattern.mid(last, m.capturedStart() - last);
    const QString key = m.captured(1);
    if (args.contains(key)) out += args.value(key).toString();
    else out += m.captured(0);
    last = m.capturedEnd();
  }
  out += pattern.mid(last);
  return out;
}

QString I18n::t(const QString &key, const QVariantMap &args) const {
  auto lookup = [&](const QString &code) -> QString {
    const auto it = catalogs.constFind(code);
    if (it == catalogs.cend()) return {};
    return it.value().value(key);
  };
  QString value = lookup(m_resolved);
  if (value.isEmpty() && m_resolved.contains('-')) {
    value = lookup(m_resolved.section('-', 0, 0));
  }
  if (value.isEmpty() && m_resolved != "en") {
    value = lookup("en");
  }
  if (value.isEmpty()) value = key;
  return interpolate(value, args);
}
