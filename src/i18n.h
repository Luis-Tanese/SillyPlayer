#pragma once
#include <QHash>
#include <QObject>
#include <QString>
#include <QVariantList>
#include <QVariantMap>

class I18n : public QObject {
  Q_OBJECT
  Q_PROPERTY(QString language READ language WRITE setLanguage NOTIFY changed)
  Q_PROPERTY(QString resolvedLanguage READ resolvedLanguage NOTIFY changed)
  Q_PROPERTY(QVariantList languages READ languages NOTIFY changed)
  Q_PROPERTY(int revision READ revision NOTIFY changed)
public:
  explicit I18n(const QString &customDir = {}, QObject *parent = nullptr);

  QString language() const { return m_language; }
  QString resolvedLanguage() const { return m_resolved; }
  QVariantList languages() const { return m_languages; }
  int revision() const { return m_revision; }

  void setCustomDir(const QString &dir);
  Q_INVOKABLE void setLanguage(const QString &code);
  Q_INVOKABLE QString t(const QString &key, const QVariantMap &args = {}) const;
  Q_INVOKABLE void reload();
  Q_INVOKABLE QVariantMap importLocaleFile(const QString &sourcePath = {});
  Q_INVOKABLE void openLocalesFolder();

  static QString resolveCode(const QString &requested, const QString &systemLocale,
                             const QStringList &availableCodes);
  static QString interpolate(const QString &pattern, const QVariantMap &args);

signals:
  void changed();

private:
  QString m_customDir;
  QString m_language = "system";
  QString m_resolved = "en";
  int m_revision = 0;
  QVariantList m_languages;
  QHash<QString, QHash<QString, QString>> catalogs;

  void loadCatalogs();
  void loadCatalogFile(const QString &code, const QString &filePath, bool custom);
  void refreshResolved();
};
