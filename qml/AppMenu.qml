import QtQuick
import QtQuick.Controls

Menu {
    id: menu
    property var lastAnchor: null
    property double closedAtMs: 0
    onClosed: closedAtMs = Date.now()
    // cooldown stops the trigger button from closing on press and popping right back open on release like a jack-in-the-box
    function togglePopup(anchor, dx, dy) {
        if (opened || (lastAnchor === anchor && (Date.now() - closedAtMs) < 250)) {
            lastAnchor = null;
            close();
            return;
        }
        lastAnchor = anchor;
        popup(anchor, dx || 0, dy || 0);
    }
    padding: 6
    background: Rectangle {
        implicitWidth: 220
        color: Theme.surface
        radius: 9
        border.color: Theme.separator
    }
}
