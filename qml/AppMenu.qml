import QtQuick
import QtQuick.Controls

Menu {
    id: menu
    // stay parented to the window overlay so popup() never reparents shared menus to ephemeral list rows or expanded player buttons
    parent: Overlay.overlay
    property var lastAnchor: null
    property double closedAtMs: 0
    onClosed: {
        closedAtMs = Date.now();
        anchorClearTimer.restart();
    }
    Timer {
        id: anchorClearTimer
        interval: 260
        onTriggered: if (!menu.opened) menu.lastAnchor = null
    }
    // cooldown stops the trigger button from closing on press and popping right back open on release like a jack-in-the-box
    function togglePopup(anchor, dx, dy) {
        if (opened || (lastAnchor === anchor && (Date.now() - closedAtMs) < 250)) {
            lastAnchor = null;
            close();
            return;
        }
        anchorClearTimer.stop();
        lastAnchor = anchor;
        if (anchor && Overlay.overlay) {
            const pt = anchor.mapToItem(Overlay.overlay, dx || 0, dy || 0);
            popup(pt.x, pt.y);
        } else {
            popup(dx || 0, dy || 0);
        }
    }
    padding: 6
    background: Rectangle {
        implicitWidth: 220
        color: Theme.surface
        radius: 9
        border.color: Theme.separator
    }
}
