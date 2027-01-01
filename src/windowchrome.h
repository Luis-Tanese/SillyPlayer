#pragma once
#ifdef Q_OS_WIN
#include <QAbstractNativeEventFilter>
#include <QCoreApplication>
#include <QEvent>
#include <QPlatformSurfaceEvent>
#include <QPointer>
#include <QTimer>
#include <QWindow>
#include <algorithm>
#include <functional>
#include <windows.h>
#include <windowsx.h>
#include <shellapi.h>

// native win32 chrome keeps aero snap, win11 rounded corners, drop shadow, and crisp edge resize on a frameless window
class WindowsChromeFilter : public QObject, public QAbstractNativeEventFilter {
  QPointer<QWindow> target;
  HWND cachedHwnd = nullptr;
  UINT quitMsg = 0;
  bool wasFullscreen = false;
  std::function<void()> onSettingChange;

  static void applyCornerPreference(HWND hwnd, bool rounded) {
    if (!hwnd) return;
    if (HMODULE dwm = LoadLibraryW(L"dwmapi.dll")) {
      using SetAttrFn = HRESULT(WINAPI *)(HWND, DWORD, LPCVOID, DWORD);
      if (auto setAttr = reinterpret_cast<SetAttrFn>(GetProcAddress(dwm, "DwmSetWindowAttribute"))) {
        // DWMWA_WINDOW_CORNER_PREFERENCE (33): DWMWCP_ROUND (2) when restored, DWMWCP_DONOTROUND (1) when maximized or fullscreen
        const DWORD pref = rounded ? 2 : 1;
        setAttr(hwnd, 33, &pref, sizeof(pref));
      }
      FreeLibrary(dwm);
    }
  }

  static void extendDwmFrame(HWND hwnd) {
    if (!hwnd) return;
    // load dwmapi dynamically so mingw link flags stay untouched
    if (HMODULE dwm = LoadLibraryW(L"dwmapi.dll")) {
      struct Margins { int left, right, top, bottom; };
      using ExtendFn = HRESULT(WINAPI *)(HWND, const Margins *);
      if (auto extend = reinterpret_cast<ExtendFn>(GetProcAddress(dwm, "DwmExtendFrameIntoClientArea"))) {
        const Margins m{0, 0, 0, 1};
        extend(hwnd, &m);
      }
      FreeLibrary(dwm);
    }
  }

  HWND resolveHwnd() {
    if (!target || !target->handle()) return nullptr;
    cachedHwnd = reinterpret_cast<HWND>(target->winId());
    return cachedHwnd;
  }

  void syncCornerPreference() {
    const auto hwnd = resolveHwnd();
    if (!hwnd) return;
    const auto st = target->windowStates();
    const bool sharp = IsZoomed(hwnd) || st.testFlag(Qt::WindowMaximized) || st.testFlag(Qt::WindowFullScreen);
    applyCornerPreference(hwnd, !sharp);
  }

  void applyChrome() {
    const auto hwnd = resolveHwnd();
    if (!hwnd) return;
    const bool fs = target->windowStates().testFlag(Qt::WindowFullScreen);
    if (!fs) {
      // restore standard resizable styles so windows aero snap and taskbar animations work
      LONG_PTR style = GetWindowLongPtrW(hwnd, GWL_STYLE);
      const LONG_PTR desired = style | WS_THICKFRAME | WS_CAPTION | WS_MINIMIZEBOX | WS_MAXIMIZEBOX | WS_SYSMENU;
      if (desired != style) SetWindowLongPtrW(hwnd, GWL_STYLE, desired);
    }
    extendDwmFrame(hwnd);
    syncCornerPreference();
    // trigger WM_NCCALCSIZE while the native event filter is already installed so windows drops the native title bar
    SetWindowPos(hwnd, nullptr, 0, 0, 0, 0,
                 SWP_FRAMECHANGED | SWP_NOMOVE | SWP_NOSIZE | SWP_NOZORDER | SWP_NOACTIVATE);
  }

protected:
  bool eventFilter(QObject *watched, QEvent *event) override {
    if (watched == target && event->type() == QEvent::PlatformSurface) {
      const auto *surf = static_cast<QPlatformSurfaceEvent *>(event);
      if (surf->surfaceEventType() == QPlatformSurfaceEvent::SurfaceAboutToBeDestroyed) {
        cachedHwnd = nullptr;
      } else if (surf->surfaceEventType() == QPlatformSurfaceEvent::SurfaceCreated) {
        QTimer::singleShot(0, this, [this] { applyChrome(); });
      }
    }
    return QObject::eventFilter(watched, event);
  }

public:
  explicit WindowsChromeFilter(QWindow *window, std::function<void()> settingChange = {}, QObject *parent = nullptr)
      : QObject(parent), target(window), onSettingChange(std::move(settingChange)) {
    quitMsg = RegisterWindowMessageW(L"SillyPlayer.InstallerQuit");
  }

  // call only after QCoreApplication::installNativeEventFilter so SWP_FRAMECHANGED never falls through to DefWindowProc
  void install() {
    if (!target) return;
    wasFullscreen = target->windowStates().testFlag(Qt::WindowFullScreen);
    target->installEventFilter(this);
    QObject::connect(target, &QWindow::windowStateChanged, this, [this](Qt::WindowStates st) {
      const bool fs = st.testFlag(Qt::WindowFullScreen);
      if (wasFullscreen && !fs) applyChrome();
      else syncCornerPreference();
      wasFullscreen = fs;
    });
    QObject::connect(target, &QWindow::visibleChanged, this, [this](bool visible) {
      if (!visible) return;
      // re-sync frame after tray restore so ShowWindow never leaves a native title bar behind
      applyChrome();
      QTimer::singleShot(0, this, [this] {
        if (target && target->isVisible()) applyChrome();
      });
    });
    applyChrome();
  }

  bool nativeEventFilter(const QByteArray &, void *message, qintptr *result) override {
    const auto *msg = static_cast<MSG *>(message);
    if (!msg) return false;
    if (quitMsg != 0 && msg->message == quitMsg) {
      QCoreApplication::quit();
      if (result) *result = 1;
      return true;
    }
    if (!target) return false;
    const auto hwnd = cachedHwnd ? cachedHwnd : resolveHwnd();
    if (!hwnd || msg->hwnd != hwnd) return false;

    if (msg->message == WM_SETTINGCHANGE) {
      if (onSettingChange) QTimer::singleShot(0, this, [this] { if (onSettingChange) onSettingChange(); });
      return false;
    }

    if (msg->message == WM_DWMCOMPOSITIONCHANGED) {
      extendDwmFrame(hwnd);
      syncCornerPreference();
      return false;
    }

    if (msg->message == WM_SIZE) {
      if (msg->wParam == SIZE_MAXIMIZED) applyCornerPreference(hwnd, false);
      else if (msg->wParam == SIZE_RESTORED) {
        const bool fs = target->windowStates().testFlag(Qt::WindowFullScreen);
        applyCornerPreference(hwnd, !fs);
      }
      return false;
    }

    if (msg->message == WM_NCCALCSIZE) {
      if (msg->wParam == TRUE) {
        auto *params = reinterpret_cast<NCCALCSIZE_PARAMS *>(msg->lParam);
        if (IsZoomed(hwnd) && !target->windowStates().testFlag(Qt::WindowFullScreen)) {
          // clamp maximized frameless window to the monitor work area so it never clips 8px off-screen or hides the taskbar
          MONITORINFO mi{};
          mi.cbSize = sizeof(mi);
          const HMONITOR mon = MonitorFromWindow(hwnd, MONITOR_DEFAULTTONEAREST);
          if (GetMonitorInfoW(mon, &mi)) {
            RECT work = mi.rcWork;
            if (work.left == mi.rcMonitor.left && work.top == mi.rcMonitor.top &&
                work.right == mi.rcMonitor.right && work.bottom == mi.rcMonitor.bottom) {
              APPBARDATA abd{};
              abd.cbSize = sizeof(abd);
              const UINT_PTR state = SHAppBarMessage(ABM_GETSTATE, &abd);
              if ((state & ABS_AUTOHIDE) != 0) {
                // inset the auto-hide taskbar edge by 1px so hovering the monitor border still reveals it
                APPBARDATA pos{};
                pos.cbSize = sizeof(pos);
                UINT edge = UINT(-1);
                if (SHAppBarMessage(ABM_GETTASKBARPOS, &pos)) {
                  const RECT tb = pos.rc;
                  // only inset when the auto-hide taskbar lives on this monitor
                  edge = (MonitorFromRect(&tb, MONITOR_DEFAULTTONULL) == mon) ? pos.uEdge : UINT(-1);
                }
                if (edge == ABE_LEFT) work.left += 1;
                else if (edge == ABE_TOP) work.top += 1;
                else if (edge == ABE_RIGHT) work.right -= 1;
                else if (edge == ABE_BOTTOM) work.bottom -= 1;
              }
            }
            params->rgrc[0] = work;
          }
        }
      }
      if (result) *result = 0;
      return true;
    }

    if (msg->message == WM_NCHITTEST) {
      if (IsZoomed(hwnd) || target->windowStates().testFlag(Qt::WindowFullScreen)) return false;
      RECT rc{};
      if (!GetWindowRect(hwnd, &rc)) return false;
      const int x = GET_X_LPARAM(msg->lParam);
      const int y = GET_Y_LPARAM(msg->lParam);
      const int border = std::max(6, int(6.0 * target->devicePixelRatio()));
      const bool left = x >= rc.left && x < rc.left + border;
      const bool right = x < rc.right && x >= rc.right - border;
      const bool top = y >= rc.top && y < rc.top + border;
      const bool bottom = y < rc.bottom && y >= rc.bottom - border;
      const qintptr hit = (top && left) ? HTTOPLEFT
                        : (top && right) ? HTTOPRIGHT
                        : (bottom && left) ? HTBOTTOMLEFT
                        : (bottom && right) ? HTBOTTOMRIGHT
                        : left ? HTLEFT
                        : right ? HTRIGHT
                        : top ? HTTOP
                        : bottom ? HTBOTTOM
                        : 0;
      if (hit != 0) {
        if (result) *result = hit;
        return true;
      }
    }
    return false;
  }
};
#endif
