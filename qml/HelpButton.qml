import QtQuick
import QtQuick.Controls

ToolButton {
    id: button
    required property string explanation
    property bool pinned: false
    readonly property bool showing: tip.visible
    implicitHeight: 26
    implicitWidth: 26
    padding: 0
    hoverEnabled: true
    Accessible.name: Theme.t("common.help")
    Accessible.description: explanation
    background: Item {
        Rectangle {
            anchors.centerIn: parent
            width: 18; height: 18; radius: 9
            color: tip.visible ? Theme.hover : "transparent"
        }
    }
    contentItem: Item {
        // vector icon stays centered across custom fonts and dpi without font descender shift
        AppIcon {
            anchors.centerIn: parent
            glyph: "circle-help"
            width: 16
            height: 16
            color: button.visualFocus || tip.visible ? Theme.accent : Theme.muted
        }
    }
    function dismiss() { tip.close(); }
    onHoveredChanged: {
        if (pinned) return;
        if (visible && hovered && !Theme.pinnedHelp) tip.open();
        else tip.close();
    }
    onClicked: {
        if (pinned) tip.close();
        else {
            if (Theme.pinnedHelp && Theme.pinnedHelp !== button && Theme.pinnedHelp.dismiss)
                Theme.pinnedHelp.dismiss();
            pinned = true;
            Theme.pinnedHelp = button;
            tip.open();
            tip.forceActiveFocus();
        }
    }
    onVisibleChanged: if (!visible) tip.close()
    Component.onDestruction: {
        if (tip) tip.close();
        if (Theme.pinnedHelp === button) Theme.pinnedHelp = null;
    }
    Popup {
        id: tip
        y: button.height + 2
        x: (button.width - width) / 2
        margins: 8
        padding: 12
        width: Math.max(120, Math.min(Math.round(300 * Math.max(1.0, Theme.fontScale)), (button.Window.width || 400) - 16))
        closePolicy: Popup.CloseOnEscape | Popup.CloseOnPressOutsideParent
        onClosed: {
            if (Theme.pinnedHelp === button) Theme.pinnedHelp = null;
            button.pinned = false;
        }
        background: Rectangle {
            radius: Theme.controlRadius
            color: Theme.base
            border.color: Theme.rail
        }
        contentItem: Label {
            text: button.explanation
            textFormat: Text.PlainText
            wrapMode: Text.Wrap
            color: Theme.text
            font.pixelSize: Theme.fs(13)
        }
    }
}
