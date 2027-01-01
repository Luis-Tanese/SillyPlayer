#pragma once
#include "store.h"
#include <QElapsedTimer>
#include <QMap>
#include <QObject>
#include <QVariantList>
#include <QVariantMap>
#ifdef Q_OS_LINUX
#include <QDBusVariant>
#endif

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
  Q_PROPERTY(bool followSystemFontSize READ followSystemFontSize NOTIFY scaleChanged)
  Q_PROPERTY(double systemFontScale READ systemFontScale NOTIFY scaleChanged)
  Q_PROPERTY(double fontScale READ fontScale NOTIFY scaleChanged)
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
  bool followSystemFontSize() const { return m_followSystemFontSize; }
  double systemFontScale() const { return m_systemFontScale; }
  double fontScale() const { return m_followSystemFontSize ? m_systemFontScale : 1.0; }

  Q_INVOKABLE void selectFont(const QString &selectionId);
  Q_INVOKABLE void setFollowSystemFontSize(bool enabled);
  Q_INVOKABLE void refreshSystemScale();
  Q_INVOKABLE QVariantMap importFontFile(const QString &sourcePath = {});
  Q_INVOKABLE QVariantMap removeCustomFont(const QString &fileName);
  Q_INVOKABLE void reload() { scanCustomFonts(); apply(); refreshSystemScale(); }
  Q_INVOKABLE void openFontsFolder();
  static QString bundledFontDir();
  static double clampFontScale(double raw);
  static double parseFontScaleFromName(const QString &fontSpec, double baselinePt);
  static double parseKdeFontScale(const QString &fontSpec, double baselinePt = 10.0);

signals:
  void changed();
  void scaleChanged();

protected:
  bool eventFilter(QObject *watched, QEvent *event) override;

private slots:
#ifdef Q_OS_LINUX
  void onPortalSettingChanged(const QString &ns, const QString &key, const QDBusVariant &value);
#endif

private:
  struct CustomFont { QString fileName, path, family; int fontId = -1; };
  void ensureBundledLoaded();
  void scanCustomFonts();
  void apply();
  double detectSystemFontScale() const;

  Store *s = nullptr;
  QString m_fontsDir, m_defaultFamily = "Noto Sans", m_systemFamily, m_activeFamily = "Noto Sans";
  QMap<QString, CustomFont> m_custom;
  QElapsedTimer m_lastScaleCheck;
  double m_systemFontScale = 1.0;
  bool m_followSystemFontSize = false;
  bool m_applyingFont = false;
  int m_revision = 0;
};
