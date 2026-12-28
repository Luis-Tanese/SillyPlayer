#include "globalhotkeys.h"
#include <QGuiApplication>
#include <QKeySequence>
#include <QSet>

#ifdef Q_OS_WIN
#include <windows.h>
#endif

#ifdef SILLYPLAYER_X11
#include <X11/Xlib.h>
#include <X11/keysym.h>
#ifdef Q_OS_LINUX
#include <X11/XF86keysym.h>
#endif
#if __has_include(<xcb/xcb.h>)
#include <xcb/xcb.h>
#define SILLY_HAS_XCB 1
#endif
#endif

namespace {
struct KeyToken {
  const char *name;
  int qtKey;
};

constexpr KeyToken kNamedKeys[] = {
    {"Space", Qt::Key_Space},
    {"Left", Qt::Key_Left},
    {"Right", Qt::Key_Right},
    {"Up", Qt::Key_Up},
    {"Down", Qt::Key_Down},
    {"Home", Qt::Key_Home},
    {"End", Qt::Key_End},
    {"PageUp", Qt::Key_PageUp},
    {"PageDown", Qt::Key_PageDown},
    {"Insert", Qt::Key_Insert},
    {"Delete", Qt::Key_Delete},
    {"Tab", Qt::Key_Tab},
    {"Return", Qt::Key_Return},
    {"Enter", Qt::Key_Return},
    {"Backspace", Qt::Key_Backspace},
    {"Plus", Qt::Key_Plus},
    {"Minus", Qt::Key_Minus},
    {"Equal", Qt::Key_Equal},
    {"MediaPlay", Qt::Key_MediaPlay},
    {"MediaPause", Qt::Key_MediaPause},
    {"MediaTogglePlayPause", Qt::Key_MediaTogglePlayPause},
    {"MediaStop", Qt::Key_MediaStop},
    {"MediaNext", Qt::Key_MediaNext},
    {"MediaPrevious", Qt::Key_MediaPrevious},
};

bool isFunctionOrMediaKey(int key) {
  return (key >= Qt::Key_F1 && key <= Qt::Key_F24) ||
         key == Qt::Key_MediaPlay || key == Qt::Key_MediaPause ||
         key == Qt::Key_MediaTogglePlayPause || key == Qt::Key_MediaStop ||
         key == Qt::Key_MediaNext || key == Qt::Key_MediaPrevious;
}

QString keyNameForQt(int key) {
  if (key >= Qt::Key_A && key <= Qt::Key_Z)
    return QString(QChar('A' + (key - Qt::Key_A)));
  if (key >= Qt::Key_0 && key <= Qt::Key_9)
    return QString(QChar('0' + (key - Qt::Key_0)));
  if (key >= Qt::Key_F1 && key <= Qt::Key_F24)
    return "F" + QString::number(key - Qt::Key_F1 + 1);
  for (const auto &entry : kNamedKeys) {
    if (entry.qtKey == key) return QString::fromLatin1(entry.name);
  }
  return {};
}

int qtKeyFromName(const QString &token) {
  if (token.size() == 1) {
    const QChar c = token[0].toUpper();
    if (c >= 'A' && c <= 'Z') return Qt::Key_A + (c.unicode() - 'A');
    if (c >= '0' && c <= '9') return Qt::Key_0 + (c.unicode() - '0');
  }
  if (token.size() >= 2 && (token[0] == 'F' || token[0] == 'f')) {
    bool ok = false;
    const int n = token.mid(1).toInt(&ok);
    if (ok && n >= 1 && n <= 24) return Qt::Key_F1 + (n - 1);
  }
  for (const auto &entry : kNamedKeys) {
    if (token.compare(QLatin1String(entry.name), Qt::CaseInsensitive) == 0)
      return entry.qtKey;
  }
  return 0;
}

#ifdef Q_OS_WIN
UINT qtKeyToWinVk(int key) {
  if (key >= Qt::Key_A && key <= Qt::Key_Z) return UINT('A' + (key - Qt::Key_A));
  if (key >= Qt::Key_0 && key <= Qt::Key_9) return UINT('0' + (key - Qt::Key_0));
  if (key >= Qt::Key_F1 && key <= Qt::Key_F24) return UINT(VK_F1 + (key - Qt::Key_F1));
  switch (key) {
    case Qt::Key_Space: return VK_SPACE;
    case Qt::Key_Left: return VK_LEFT;
    case Qt::Key_Right: return VK_RIGHT;
    case Qt::Key_Up: return VK_UP;
    case Qt::Key_Down: return VK_DOWN;
    case Qt::Key_Home: return VK_HOME;
    case Qt::Key_End: return VK_END;
    case Qt::Key_PageUp: return VK_PRIOR;
    case Qt::Key_PageDown: return VK_NEXT;
    case Qt::Key_Insert: return VK_INSERT;
    case Qt::Key_Delete: return VK_DELETE;
    case Qt::Key_Tab: return VK_TAB;
    case Qt::Key_Return: return VK_RETURN;
    case Qt::Key_Backspace: return VK_BACK;
    case Qt::Key_Plus:
    case Qt::Key_Equal: return VK_OEM_PLUS;
    case Qt::Key_Minus: return VK_OEM_MINUS;
    case Qt::Key_MediaPlay:
    case Qt::Key_MediaPause:
    case Qt::Key_MediaTogglePlayPause: return VK_MEDIA_PLAY_PAUSE;
    case Qt::Key_MediaStop: return VK_MEDIA_STOP;
    case Qt::Key_MediaNext: return VK_MEDIA_NEXT_TRACK;
    case Qt::Key_MediaPrevious: return VK_MEDIA_PREV_TRACK;
    default: return 0;
  }
}

UINT qtModsToWin(Qt::KeyboardModifiers mods) {
  UINT out = MOD_NOREPEAT;
  if (mods & Qt::ControlModifier) out |= MOD_CONTROL;
  if (mods & Qt::AltModifier) out |= MOD_ALT;
  if (mods & Qt::ShiftModifier) out |= MOD_SHIFT;
  if (mods & Qt::MetaModifier) out |= MOD_WIN;
  return out;
}
#endif

#ifdef SILLYPLAYER_X11
bool g_x11GrabFailed = false;
int x11GrabErrorHandler(Display *, XErrorEvent *ev) {
  if (ev && (ev->error_code == BadAccess || ev->error_code == BadValue))
    g_x11GrabFailed = true;
  return 0;
}

KeySym qtKeyToX11Sym(int key) {
  if (key >= Qt::Key_A && key <= Qt::Key_Z) return XK_a + (key - Qt::Key_A);
  if (key >= Qt::Key_0 && key <= Qt::Key_9) return XK_0 + (key - Qt::Key_0);
  if (key >= Qt::Key_F1 && key <= Qt::Key_F24) return XK_F1 + (key - Qt::Key_F1);
  switch (key) {
    case Qt::Key_Space: return XK_space;
    case Qt::Key_Left: return XK_Left;
    case Qt::Key_Right: return XK_Right;
    case Qt::Key_Up: return XK_Up;
    case Qt::Key_Down: return XK_Down;
    case Qt::Key_Home: return XK_Home;
    case Qt::Key_End: return XK_End;
    case Qt::Key_PageUp: return XK_Page_Up;
    case Qt::Key_PageDown: return XK_Page_Down;
    case Qt::Key_Insert: return XK_Insert;
    case Qt::Key_Delete: return XK_Delete;
    case Qt::Key_Tab: return XK_Tab;
    case Qt::Key_Return: return XK_Return;
    case Qt::Key_Backspace: return XK_BackSpace;
    case Qt::Key_Plus: return XK_plus;
    case Qt::Key_Minus: return XK_minus;
    case Qt::Key_Equal: return XK_equal;
#ifdef XF86XK_AudioPlay
    case Qt::Key_MediaPlay: return XF86XK_AudioPlay;
    case Qt::Key_MediaPause: return XF86XK_AudioPause;
    case Qt::Key_MediaTogglePlayPause: return XF86XK_AudioPlay;
    case Qt::Key_MediaStop: return XF86XK_AudioStop;
    case Qt::Key_MediaNext: return XF86XK_AudioNext;
    case Qt::Key_MediaPrevious: return XF86XK_AudioPrev;
#endif
    default: return NoSymbol;
  }
}

unsigned int qtModsToX11(Qt::KeyboardModifiers mods) {
  unsigned int out = 0;
  if (mods & Qt::ControlModifier) out |= ControlMask;
  if (mods & Qt::AltModifier) out |= Mod1Mask;
  if (mods & Qt::ShiftModifier) out |= ShiftMask;
  if (mods & Qt::MetaModifier) out |= Mod4Mask;
  return out;
}

Display *x11Display() {
  if (!qGuiApp || QGuiApplication::platformName() != "xcb") return nullptr;
  auto *native = qGuiApp->nativeInterface<QNativeInterface::QX11Application>();
  return native ? native->display() : nullptr;
}
#endif
} // namespace

const QList<GlobalHotkeys::ActionSpec> &GlobalHotkeys::specs() {
  static const QList<ActionSpec> list{
      {"playPause", "shortcuts.global.action.playPause", "Play / Pause Music", "Ctrl+Alt+Space"},
      {"next", "shortcuts.global.action.next", "Next Song", "Ctrl+Alt+Right"},
      {"previous", "shortcuts.global.action.previous", "Previous Song", "Ctrl+Alt+Left"},
      {"stop", "shortcuts.global.action.stop", "Stop Playback", ""},
      {"volumeUp", "shortcuts.global.action.volumeUp", "Volume Up 5%", "Ctrl+Alt+Up"},
      {"volumeDown", "shortcuts.global.action.volumeDown", "Volume Down 5%", "Ctrl+Alt+Down"},
      {"mute", "shortcuts.global.action.mute", "Mute / Unmute", "Ctrl+Alt+M"},
      {"likeCurrent", "shortcuts.global.action.likeCurrent", "Like / Unlike Current Song", "Ctrl+Alt+L"},
      {"toggleWindow", "shortcuts.global.action.toggleWindow", "Show / Hide SillyPlayer", ""},
  };
  return list;
}

QVariantMap GlobalHotkeys::defaultBindings() {
  QVariantMap out;
  for (const auto &s : specs()) out.insert(s.id, s.defaultShortcut);
  return out;
}

bool GlobalHotkeys::parseShortcut(const QString &sequence, Qt::KeyboardModifiers *mods,
                                  int *qtKey, QString *canonical) {
  const QString trimmed = sequence.trimmed();
  if (trimmed.isEmpty()) return false;
  Qt::KeyboardModifiers m = Qt::NoModifier;
  int key = 0;
  const auto parts = trimmed.split('+', Qt::SkipEmptyParts);
  for (const auto &rawPart : parts) {
    const QString part = rawPart.trimmed();
    if (part.compare("Ctrl", Qt::CaseInsensitive) == 0 ||
        part.compare("Control", Qt::CaseInsensitive) == 0) {
      m |= Qt::ControlModifier;
    } else if (part.compare("Alt", Qt::CaseInsensitive) == 0) {
      m |= Qt::AltModifier;
    } else if (part.compare("Shift", Qt::CaseInsensitive) == 0) {
      m |= Qt::ShiftModifier;
    } else if (part.compare("Meta", Qt::CaseInsensitive) == 0 ||
               part.compare("Super", Qt::CaseInsensitive) == 0 ||
               part.compare("Win", Qt::CaseInsensitive) == 0) {
      m |= Qt::MetaModifier;
    } else {
      if (key != 0) return false;
      key = qtKeyFromName(part);
      if (key == 0) return false;
    }
  }
  if (key == 0) return false;
  // disallow bare typing keys globally so users cant accidentally lock out keyboard input
  if (m == Qt::NoModifier && !isFunctionOrMediaKey(key)) return false;
  if (m == Qt::ShiftModifier && !isFunctionOrMediaKey(key)) return false;
  if (mods) *mods = m;
  if (qtKey) *qtKey = key;
  if (canonical) {
    QStringList out;
    if (m & Qt::ControlModifier) out << "Ctrl";
    if (m & Qt::AltModifier) out << "Alt";
    if (m & Qt::ShiftModifier) out << "Shift";
    if (m & Qt::MetaModifier) out << "Meta";
    out << keyNameForQt(key);
    *canonical = out.join('+');
  }
  return true;
}

GlobalHotkeys::GlobalHotkeys(QObject *parent) : QObject(parent), m_bindings(defaultBindings()) {
#ifdef Q_OS_WIN
  m_supported = true;
  m_backend = "Windows";
#elif defined(SILLYPLAYER_X11)
  const QString platform = QGuiApplication::platformName();
  if (platform == "xcb" && x11Display() != nullptr) {
    m_supported = true;
    m_backend = "X11";
  } else if (platform.startsWith("wayland")) {
    m_supported = false;
    m_backend = "Wayland";
  } else {
    m_supported = false;
    m_backend = platform.isEmpty() ? "Unavailable" : platform;
  }
#else
  m_supported = false;
  m_backend = "Unavailable";
#endif
  m_status = m_supported ? "Off" : (m_backend == "Wayland" ? "Wayland Session" : "Unavailable");
}

GlobalHotkeys::~GlobalHotkeys() { unregisterAll(); }

QVariantList GlobalHotkeys::actions() const {
  QVariantList list;
  for (const auto &s : specs()) {
    list << QVariantMap{
        {"id", s.id},
        {"labelKey", s.labelKey},
        {"label", s.fallbackLabel},
        {"shortcut", m_bindings.value(s.id).toString()},
        {"defaultShortcut", s.defaultShortcut},
        {"registered", m_registered.value(s.id, false)},
        {"conflict", m_conflicts.value(s.id, false)},
    };
  }
  return list;
}

void GlobalHotkeys::configure(bool enabled, const QVariantMap &bindings) {
  m_enabled = enabled;
  m_bindings = defaultBindings();
  for (const auto &s : specs()) {
    if (!bindings.contains(s.id)) continue;
    const QString raw = bindings.value(s.id).toString().trimmed();
    if (raw.isEmpty()) {
      m_bindings[s.id] = "";
    } else {
      QString canon;
      if (parseShortcut(raw, nullptr, nullptr, &canon)) m_bindings[s.id] = canon;
    }
  }
  applyRegistrations();
  emit changed();
}

void GlobalHotkeys::setEnabled(bool enabled) {
  if (m_enabled == enabled) return;
  m_enabled = enabled;
  applyRegistrations();
  emit bindingsChanged(m_enabled, m_bindings);
  emit changed();
}

void GlobalHotkeys::setBinding(const QString &actionId, const QString &sequence) {
  bool known = false;
  for (const auto &s : specs()) {
    if (s.id == actionId) {
      known = true;
      break;
    }
  }
  if (!known) return;
  QString normalized;
  if (!sequence.trimmed().isEmpty()) {
    if (!parseShortcut(sequence, nullptr, nullptr, &normalized)) return;
    // clear any other action already using the exact same combo
    for (auto it = m_bindings.begin(); it != m_bindings.end(); ++it) {
      if (it.key() != actionId && it.value().toString().compare(normalized, Qt::CaseInsensitive) == 0)
        it.value() = "";
    }
  }
  m_bindings[actionId] = normalized;
  applyRegistrations();
  emit bindingsChanged(m_enabled, m_bindings);
  emit changed();
}

void GlobalHotkeys::resetDefaults() {
  m_bindings = defaultBindings();
  applyRegistrations();
  emit bindingsChanged(m_enabled, m_bindings);
  emit changed();
}

QString GlobalHotkeys::formatKeyEvent(int qtKey, int qtModifiers) const {
  if (qtKey == Qt::Key_Control || qtKey == Qt::Key_Shift || qtKey == Qt::Key_Alt ||
      qtKey == Qt::Key_Meta || qtKey == Qt::Key_AltGr || qtKey == Qt::Key_Escape)
    return {};
  const QString name = keyNameForQt(qtKey);
  if (name.isEmpty()) return {};
  const Qt::KeyboardModifiers mods(qtModifiers & (Qt::ControlModifier | Qt::AltModifier | Qt::ShiftModifier | Qt::MetaModifier));
  QStringList parts;
  if (mods & Qt::ControlModifier) parts << "Ctrl";
  if (mods & Qt::AltModifier) parts << "Alt";
  if (mods & Qt::ShiftModifier) parts << "Shift";
  if (mods & Qt::MetaModifier) parts << "Meta";
  parts << name;
  QString canon;
  return parseShortcut(parts.join('+'), nullptr, nullptr, &canon) ? canon : QString();
}

void GlobalHotkeys::unregisterAll() {
#ifdef Q_OS_WIN
  for (const auto &reg : m_active) UnregisterHotKey(nullptr, reg.id);
#elif defined(SILLYPLAYER_X11)
  if (Display *dpy = x11Display(); dpy && !m_active.isEmpty()) {
    const Window root = DefaultRootWindow(dpy);
    static constexpr unsigned int lockMasks[] = {0, Mod2Mask, LockMask, Mod2Mask | LockMask};
    for (const auto &reg : m_active) {
      for (unsigned int mask : lockMasks) {
        XUngrabKey(dpy, int(reg.nativeKey), reg.nativeMods | mask, root);
      }
    }
    XFlush(dpy);
  }
#endif
  m_active.clear();
  m_registered.clear();
  m_conflicts.clear();
}

void GlobalHotkeys::applyRegistrations() {
  unregisterAll();
  if (!m_supported) {
    m_status = m_backend == "Wayland" ? "Wayland Session" : "Unavailable";
    return;
  }
  if (!m_enabled) {
    m_status = "Off";
    return;
  }
  int nextId = 0x5100;
  int registeredCount = 0;
  int conflictCount = 0;
  int unsupportedCount = 0;
  for (const auto &s : specs()) {
    const QString seq = m_bindings.value(s.id).toString().trimmed();
    if (seq.isEmpty()) continue;
    Qt::KeyboardModifiers mods = Qt::NoModifier;
    int qtKey = 0;
    if (!parseShortcut(seq, &mods, &qtKey)) {
      m_conflicts[s.id] = true;
      ++unsupportedCount;
      continue;
    }
#ifdef Q_OS_WIN
    const UINT vk = qtKeyToWinVk(qtKey);
    const UINT winMods = qtModsToWin(mods);
    if (vk == 0) {
      m_conflicts[s.id] = true;
      ++unsupportedCount;
      continue;
    }
    const int id = nextId++;
    if (RegisterHotKey(nullptr, id, winMods, vk)) {
      m_active << ActiveRegistration{id, s.id, vk, winMods};
      m_registered[s.id] = true;
      ++registeredCount;
    } else {
      m_conflicts[s.id] = true;
      ++conflictCount;
    }
#elif defined(SILLYPLAYER_X11)
    Display *dpy = x11Display();
    if (!dpy) {
      m_conflicts[s.id] = true;
      ++unsupportedCount;
      continue;
    }
    const KeySym sym = qtKeyToX11Sym(qtKey);
    const KeyCode code = sym == NoSymbol ? 0 : XKeysymToKeycode(dpy, sym);
    if (code == 0) {
      m_conflicts[s.id] = true;
      ++unsupportedCount;
      continue;
    }
    const unsigned int xMods = qtModsToX11(mods);
    const Window root = DefaultRootWindow(dpy);
    static constexpr unsigned int lockMasks[] = {0, Mod2Mask, LockMask, Mod2Mask | LockMask};
    g_x11GrabFailed = false;
    auto prevHandler = XSetErrorHandler(x11GrabErrorHandler);
    for (unsigned int mask : lockMasks) {
      XGrabKey(dpy, code, xMods | mask, root, False, GrabModeAsync, GrabModeAsync);
    }
    XSync(dpy, False);
    XSetErrorHandler(prevHandler);
    if (g_x11GrabFailed) {
      for (unsigned int mask : lockMasks) {
        XUngrabKey(dpy, code, xMods | mask, root);
      }
      XFlush(dpy);
      m_conflicts[s.id] = true;
      ++conflictCount;
    } else {
      m_active << ActiveRegistration{nextId++, s.id, unsigned(code), xMods};
      m_registered[s.id] = true;
      ++registeredCount;
    }
#else
    Q_UNUSED(nextId);
#endif
  }
  if (conflictCount > 0 && unsupportedCount > 0) {
    m_status = QString("Active (%1) · %2 in use · %3 unsupported").arg(m_backend).arg(conflictCount).arg(unsupportedCount);
  } else if (conflictCount > 0) {
    m_status = QString("Active (%1) · %2 in use by another app").arg(m_backend).arg(conflictCount);
  } else if (unsupportedCount > 0) {
    m_status = QString("Active (%1) · %2 unsupported").arg(m_backend).arg(unsupportedCount);
  } else if (registeredCount > 0) {
    m_status = QString("Active (%1 · %2 bound)").arg(m_backend).arg(registeredCount);
  } else {
    m_status = QString("Enabled (%1 · no shortcuts set)").arg(m_backend);
  }
}

bool GlobalHotkeys::nativeEventFilter(const QByteArray &eventType, void *message, qintptr *) {
  if (!m_enabled || m_active.isEmpty() || !message) return false;
#ifdef Q_OS_WIN
  Q_UNUSED(eventType);
  const auto *msg = static_cast<MSG *>(message);
  if (msg->message != WM_HOTKEY) return false;
  const int id = int(msg->wParam);
  for (const auto &reg : m_active) {
    if (reg.id == id) {
      emit triggered(reg.actionId);
      return true;
    }
  }
  return false;
#elif defined(SILLYPLAYER_X11)
  if (eventType != "xcb_generic_event_t") return false;
#ifdef SILLY_HAS_XCB
  const auto *generic = static_cast<xcb_generic_event_t *>(message);
  if ((generic->response_type & ~0x80) != XCB_KEY_PRESS) return false;
  const auto *kp = static_cast<xcb_key_press_event_t *>(message);
  const unsigned int code = kp->detail;
  const unsigned int mods = kp->state & (ControlMask | Mod1Mask | ShiftMask | Mod4Mask);
#else
  struct RawXcbKeyEvent {
    quint8 response_type;
    quint8 detail;
    quint16 sequence;
    quint32 time;
    quint32 root;
    quint32 event;
    quint32 child;
    qint16 root_x, root_y, event_x, event_y;
    quint16 state;
  };
  const auto *kp = static_cast<RawXcbKeyEvent *>(message);
  if ((kp->response_type & ~0x80) != 2) return false;
  const unsigned int code = kp->detail;
  const unsigned int mods = kp->state & (ControlMask | Mod1Mask | ShiftMask | Mod4Mask);
#endif
  for (const auto &reg : m_active) {
    if (reg.nativeKey == code && reg.nativeMods == mods) {
      emit triggered(reg.actionId);
      return true;
    }
  }
  return false;
#else
  Q_UNUSED(eventType);
  return false;
#endif
}
