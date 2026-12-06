#pragma once
#include <QEvent>
#include <QPointer>
#include <QQuickWindow>
#include <QTimer>
#include <functional>

// release scene nodes on hide, retaining the graphics device on GPU backends
// destroying the device on OpenGL lets Qt 6.4 reuse cached image textures from the old device, producing black covers on some drivers
// playback lives separately
class WindowRenderLifecycle : public QObject {
public:
  explicit WindowRenderLifecycle(QQuickWindow *window, std::function<void()> onHidden = {},
                                 std::function<void(bool)> onVisibilityChanged = {})
      : QObject(window), window(window), onHidden(std::move(onHidden)),
        onVisibilityChanged(std::move(onVisibilityChanged)) {
    window->setPersistentGraphics(QQuickWindow::graphicsApi() != QSGRendererInterface::Software);
    window->setPersistentSceneGraph(false);
    window->installEventFilter(this);
  }
protected:
  bool eventFilter(QObject *watched, QEvent *event) override {
    if (watched == window && (event->type() == QEvent::Expose ||
        event->type() == QEvent::WindowStateChange || event->type() == QEvent::Hide ||
        event->type() == QEvent::Show || event->type() == QEvent::PlatformSurface)) {
      if (!queued) {
        queued = true;
        QTimer::singleShot(0, this, [this] {
          queued = false;
          if (!window) return;
          const bool hidden = window->visibility() == QWindow::Minimized || !window->isVisible();
          const bool activeUi = !hidden && window->isExposed();
          if (activeUi != uiVisible) {
            uiVisible = activeUi;
            if (onVisibilityChanged) onVisibilityChanged(uiVisible);
          }
          if (hidden && !released) {
            released = true;
            window->releaseResources();
            if (onHidden) onHidden();
          } else if (activeUi) {
            released = false;
            window->update();
          }
        });
      }
    }
    return QObject::eventFilter(watched, event);
  }
private:
  QPointer<QQuickWindow> window;
  std::function<void()> onHidden;
  std::function<void(bool)> onVisibilityChanged;
  bool queued = false, released = false, uiVisible = true;
};
