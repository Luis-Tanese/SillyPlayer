import QtQuick
import QtQuick.Controls

TextField {
    id: field
    property bool search: false
    implicitHeight: Theme.controlHeight
    leftPadding: search ? 38 : 12
    rightPadding: search && text.length ? 36 : 12
    topPadding: 6
    bottomPadding: 6
    color: Theme.text
    placeholderTextColor: Theme.muted
    selectionColor: Theme.accent
    selectedTextColor: Theme.base
    selectByMouse: true
    font.pixelSize: Theme.fs(13)
    background: Rectangle {
        radius: Theme.controlRadius
        color: Theme.surface
        border.width: 1
        border.color: field.activeFocus ? Qt.alpha(Theme.accent, 0.72) : field.hovered ? Qt.alpha(Theme.accent, 0.3) : Theme.separator
    }
    FlatButton {
        visible: field.search
        anchors.left: parent.left
        anchors.leftMargin: 1
        anchors.verticalCenter: parent.verticalCenter
        glyph: "search"
        hint: Theme.t("common.search")
        icon.color: field.activeFocus ? Theme.accent : Theme.muted
        onClicked: field.accepted()
    }
    FlatButton {
        visible: field.search && field.text.length > 0
        anchors.right: parent.right
        anchors.rightMargin: 1
        anchors.verticalCenter: parent.verticalCenter
        glyph: "x"
        hint: Theme.t("common.clearSearch")
        icon.width: 14
        icon.height: 14
        onClicked: {
            field.clear();
            field.forceActiveFocus();
        }
    }
}
