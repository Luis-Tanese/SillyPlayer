#pragma once
#include <QAbstractNativeEventFilter>
#include <QHash>
#include <QObject>
#include <QString>
#include <QVariantList>
#include <QVariantMap>

class GlobalHotkeys : public QObject, public QAbstractNativeEventFilter {
  Q_OBJECT
  Q_PROPERTY(bool supported READ supported CONSTANT)
  Q_PROPERTY(bool enabled READ enabled NOTIFY changed)
  Q_PROPERTY(QString backend READ backend CONSTANT)
  Q_PROPERTY(QString status READ status NOTIFY changed)
  Q_PROPERTY(QVariantList actions READ actions NOTIFY changed)
public:
  explicit GlobalHotkeys(QObject *parent = nullptr);
  ~GlobalHotkeys() override;

  bool supported() const { return m_supported; }
  bool enabled() const { return m_enabled; }
  QString backend() const { return m_backend; }
  QString status() const { return m_status; }
  QVariantList actions() const;
  QVariantMap bindings() const { return m_bindings; }

  void configure(bool enabled, const QVariantMap &bindings);
  Q_INVOKABLE void setEnabled(bool enabled);
  Q_INVOKABLE void setBinding(const QString &actionId, const QString &sequence);
  Q_INVOKABLE void resetDefaults();
  Q_INVOKABLE QString formatKeyEvent(int qtKey, int qtModifiers) const;
  void unregisterAll();

  static QVariantMap defaultBindings();
  static bool parseShortcut(const QString &sequence, Qt::KeyboardModifiers *mods,
                            int *qtKey, QString *canonical = nullptr);

  bool nativeEventFilter(const QByteArray &eventType, void *message,
                         qintptr *result) override;

signals:
  void triggered(const QString &actionId);
  void bindingsChanged(bool enabled, const QVariantMap &bindings);
  void changed();

private:
  struct ActionSpec {
    QString id;
    QString labelKey;
    QString fallbackLabel;
    QString defaultShortcut;
  };
  struct ActiveRegistration {
    int id = 0;
    QString actionId;
    unsigned int nativeKey = 0;
    unsigned int nativeMods = 0;
  };

  static const QList<ActionSpec> &specs();
  void applyRegistrations();

  bool m_supported = false;
  bool m_enabled = false;
  QString m_backend = "Unavailable";
  QString m_status;
  QVariantMap m_bindings;
  QHash<QString, bool> m_registered;
  QHash<QString, bool> m_conflicts;
  QList<ActiveRegistration> m_active;
};
