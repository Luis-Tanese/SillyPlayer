#pragma once
#ifdef Q_OS_WIN
#include <QAbstractNativeEventFilter>
#include <QCoreApplication>
#include <QWindow>
#include <algorithm>
#include <windows.h>
#include <windowsx.h>

// native win32 chrome keeps aero snap, win11 rounded corners, drop shadow, and crisp edge resize on a frameless window
class WindowsChromeFilter : public QAbstractNativeEventFilter {
  QWindow *target = nullptr;
  UINT quitMsg = 0;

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

  void syncCornerPreference() {
    if (!target) return;
    const auto hwnd = reinterpret_cast<HWND>(target->winId());
    if (!hwnd) return;
    const auto st = target->windowStates();
    const bool sharp = IsZoomed(hwnd) || st.testFlag(Qt::WindowMaximized) || st.testFlag(Qt::WindowFullScreen);
    applyCornerPreference(hwnd, !sharp);
  }

public:
  explicit WindowsChromeFilter(QWindow *window) : target(window) {
    quitMsg = RegisterWindowMessageW(L"SillyPlayer.InstallerQuit");
    if (!target) return;
    const auto hwnd = reinterpret_cast<HWND>(target->winId());
    if (!hwnd) return;
    // restore standard resizable styles so windows aero snap and taskbar animations work
    LONG_PTR style = GetWindowLongPtrW(hwnd, GWL_STYLE);
    style |= WS_THICKFRAME | WS_CAPTION | WS_MINIMIZEBOX | WS_MAXIMIZEBOX | WS_SYSMENU;
    SetWindowLongPtrW(hwnd, GWL_STYLE, style);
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
    syncCornerPreference();
    QObject::connect(target, &QWindow::windowStateChanged, target, [this](Qt::WindowStates) {
      syncCornerPreference();
    });
    SetWindowPos(hwnd, nullptr, 0, 0, 0, 0,
                 SWP_FRAMECHANGED | SWP_NOMOVE | SWP_NOSIZE | SWP_NOZORDER | SWP_NOACTIVATE);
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
    const auto hwnd = reinterpret_cast<HWND>(target->winId());
    if (!hwnd || msg->hwnd != hwnd) return false;

    if (msg->message == WM_SIZE) {
      if (msg->wParam == SIZE_MAXIMIZED) applyCornerPreference(hwnd, false);
      else if (msg->wParam == SIZE_RESTORED) {
        const bool fs = target->windowStates().testFlag(Qt::WindowFullScreen);
        applyCornerPreference(hwnd, !fs);
      }
      return false;
    }

    if (msg->message == WM_NCCALCSIZE && msg->wParam == TRUE) {
      auto *params = reinterpret_cast<NCCALCSIZE_PARAMS *>(msg->lParam);
      if (IsZoomed(hwnd) && !target->windowStates().testFlag(Qt::WindowFullScreen)) {
        // clamp maximized frameless window to the monitor work area so it never clips 8px off-screen or hides the taskbar
        MONITORINFO mi{};
        mi.cbSize = sizeof(mi);
        if (GetMonitorInfoW(MonitorFromWindow(hwnd, MONITOR_DEFAULTTONEAREST), &mi)) {
          params->rgrc[0] = mi.rcWork;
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
      if (top && left) { *result = HTTOPLEFT; return true; }
      if (top && right) { *result = HTTOPRIGHT; return true; }
      if (bottom && left) { *result = HTBOTTOMLEFT; return true; }
      if (bottom && right) { *result = HTBOTTOMRIGHT; return true; }
      if (left) { *result = HTLEFT; return true; }
      if (right) { *result = HTRIGHT; return true; }
      if (top) { *result = HTTOP; return true; }
      if (bottom) { *result = HTBOTTOM; return true; }
    }
    return false;
  }
};
#endif
