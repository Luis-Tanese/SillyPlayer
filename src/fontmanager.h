#pragma once
#include "store.h"
#include <QMap>
#include <QObject>
#include <QVariantList>
#include <QVariantMap>

class FontManager : public QObject {
  Q_OBJECT
  Q_PROPERTY(QString activeFamily READ activeFamily NOTIFY changed)
  Q_PROPERTY(QString selectedId READ selectedId NOTIFY changed)
  Q_PROPERTY(QString defaultFamily READ defaultFamily CONSTANT)
  Q_PROPERTY(QString systemFamily READ systemFamily CONSTANT)
  Q_PROPERTY(QString fontsDir READ fontsDir CONSTANT)
  Q_PROPERTY(QVariantList customFonts READ customFonts NOTIFY changed)
  Q_PROPERTY(QVariantList options READ options NOTIFY changed)
  Q_PROPERTY(int revision READ revision NOTIFY changed)
public:
  FontManager(Store *store, const QString &dataDir, QObject *parent = nullptr);
  ~FontManager() override;

  QString activeFamily() const { return m_activeFamily; }
  QString selectedId() const;
  QString defaultFamily() const { return m_defaultFamily; }
  QString systemFamily() const { return m_systemFamily; }
  QString fontsDir() const { return m_fontsDir; }
  QVariantList customFonts() const;
  QVariantList options() const;
  int revision() const { return m_revision; }

  Q_INVOKABLE void selectFont(const QString &selectionId);
  Q_INVOKABLE QVariantMap importFontFile(const QString &sourcePath = {});
  Q_INVOKABLE QVariantMap removeCustomFont(const QString &fileName);
  Q_INVOKABLE void reload() { scanCustomFonts(); apply(); }
  Q_INVOKABLE void openFontsFolder();
  static QString bundledFontDir();

signals:
  void changed();

private:
  struct CustomFont { QString fileName, path, family; int fontId = -1; };
  void ensureBundledLoaded();
  void scanCustomFonts();
  void apply();

  Store *s = nullptr;
  QString m_fontsDir, m_defaultFamily = "Noto Sans", m_systemFamily, m_activeFamily = "Noto Sans";
  QMap<QString, CustomFont> m_custom;
  int m_revision = 0;
};
