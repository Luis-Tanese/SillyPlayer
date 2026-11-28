#include "i18n.h"
#include <QDir>
#include <QFile>
#include <QFileInfo>
#include <QJsonArray>
#include <QJsonDocument>
#include <QJsonObject>
#include <QLocale>
#include <QSet>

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
    const QDir dir(m_customDir);
    if (dir.exists()) {
      for (const auto &fi : dir.entryInfoList({"*.json"}, QDir::Files, QDir::Name)) {
        const QString code = normalizeTag(fi.completeBaseName());
        if (code.isEmpty() || code == "system" || code == "languages") continue;
        loadCatalogFile(code, fi.absoluteFilePath(), true);
        if (!knownCodes.contains(code)) {
          knownCodes.insert(code);
          const auto &map = catalogs[code];
          const QString name = map.value("_meta.name", code);
          const QString nativeName = map.value("_meta.nativeName", name);
          m_languages << QVariantMap{
              {"code", code}, {"name", name}, {"nativeName", nativeName}, {"custom", true}};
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
  QString out = pattern;
  for (auto it = args.cbegin(); it != args.cend(); ++it) {
    out.replace("{" + it.key() + "}", it.value().toString());
  }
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
