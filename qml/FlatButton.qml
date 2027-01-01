import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

ToolButton {
    id: control
    property string glyph: ""
    property string hint: ""
    property bool navigation: false
    property bool primary: false
    property bool outlined: false
    property bool danger: false
    Layout.minimumWidth: navigation ? implicitWidth : 0
    implicitHeight: Theme.controlHeight
    implicitWidth: Math.max(Theme.controlHeight, Math.ceil(labelMetrics.advanceWidth) + leftPadding + rightPadding + (glyph ? icon.width + (text ? spacing : 0) : 0))
    TextMetrics { id: labelMetrics; text: control.text; font: control.font }
    leftPadding: text ? 12 : 8
    rightPadding: text ? 12 : 8
    spacing: 8
    icon.width: 18
    icon.height: 18
    icon.color: primary ? Theme.base : danger ? Theme.danger : checked ? Theme.accent : Theme.text
    palette.buttonText: primary ? Theme.base : danger ? Theme.danger : checked ? Theme.accent : Theme.text
    font.pixelSize: Theme.fs(13)
    opacity: enabled ? 1 : 0.4
    // render plain text directly so ampersands in button labels are never consumed as mnemonics
    contentItem: Item {
        implicitWidth: contentRow.implicitWidth
        implicitHeight: contentRow.implicitHeight
        RowLayout {
            id: contentRow
            anchors.centerIn: parent
            width: Math.min(parent.width, implicitWidth)
            spacing: control.spacing
            AppIcon {
                visible: control.glyph.length > 0
                glyph: control.glyph
                width: control.icon.width
                height: control.icon.height
                color: control.icon.color
                Layout.alignment: Qt.AlignVCenter
            }
            Text {
                visible: control.text.length > 0
                text: control.text
                textFormat: Text.PlainText
                font: control.font
                color: control.palette.buttonText
                elide: Text.ElideRight
                verticalAlignment: Text.AlignVCenter
                horizontalAlignment: Text.AlignHCenter
                Layout.fillWidth: true
                Layout.alignment: Qt.AlignVCenter
            }
        }
    }
    background: Rectangle {
        radius: Theme.controlRadius
        border.width: control.visualFocus || control.outlined && !control.primary ? 1 : 0
        border.color: control.visualFocus ? Theme.accent : control.danger ? Qt.alpha(Theme.danger, 0.45) : control.hovered ? Qt.alpha(Theme.accent, 0.45) : Theme.separator
        color: control.primary
               ? (control.down ? Qt.darker(Theme.accent, 1.12) : Theme.accent)
               : control.down
                 ? Theme.hover
                 : control.hovered
                   ? Qt.alpha(control.danger ? Theme.danger : Theme.hover, control.danger ? 0.16 : 0.65)
                   : control.checked && !control.navigation
                     ? Qt.alpha(Theme.accent, 0.12)
                     : control.outlined
                       ? Qt.alpha(control.danger ? Theme.danger : Theme.hover, control.danger ? 0.08 : 0.35)
                       : "transparent"
        Rectangle {
            visible: control.navigation && control.checked
            anchors.bottom: parent.bottom
            anchors.horizontalCenter: parent.horizontalCenter
            width: parent.width - 24
            height: 2
            radius: 1
            color: Theme.accent
        }
    }
    ToolTip.visible: hovered && hint.length > 0
    ToolTip.text: hint
    Accessible.name: hint || text || glyph
}
