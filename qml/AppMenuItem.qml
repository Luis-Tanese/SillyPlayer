import QtQuick
import QtQuick.Controls
import QtQuick.Layouts
import "MenuIcons.js" as MenuIcons

MenuItem {
    id: control
    implicitHeight: Math.max(37, Theme.controlHeight + 1)
    leftPadding: 12
    rightPadding: 12
    required property string labelKey
    readonly property string glyph: MenuIcons.glyphs[labelKey] || ""
    readonly property bool destructive: glyph === "trash-2"
    text: Theme.t(labelKey)
    Accessible.name: text
    contentItem: RowLayout {
        spacing: 10
        AppIcon {
            glyph: control.glyph
            color: control.destructive ? Theme.danger : Theme.muted
            opacity: control.enabled ? 1 : 0.5
            Layout.minimumWidth: 18
            Layout.maximumWidth: 18
            Layout.preferredHeight: 18
            Layout.alignment: Qt.AlignVCenter
        }
        Label {
            text: control.text
            textFormat: Text.PlainText
            color: !control.enabled ? Theme.muted : control.destructive ? Theme.danger : Theme.text
            font.pixelSize: Theme.fs(13)
            elide: Text.ElideRight
            Layout.fillWidth: true
            Layout.alignment: Qt.AlignVCenter
        }
    }
    background: Rectangle {
        radius: 5
        color: control.highlighted ? Theme.hover : "transparent"
    }
}
