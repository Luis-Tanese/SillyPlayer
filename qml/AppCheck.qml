import QtQuick
import QtQuick.Controls

CheckBox {
    id: control
    property string help: ""
    spacing: 10
    // zero out Qt Controls default padding so the indicator and text sit dead-center with neighbor rows
    padding: 0
    leftPadding: 0
    rightPadding: 0
    topPadding: 0
    bottomPadding: 0
    implicitHeight: 36
    indicator: Rectangle {
        x: control.leftPadding
        y: Math.round((control.height - height) / 2)
        width: 18
        height: 18
        radius: 5
        color: control.checked ? Theme.accent : Theme.surface
        border.color: control.activeFocus ? Theme.accent : Theme.rail
        AppIcon {
            anchors.centerIn: parent
            width: 13
            height: 13
            glyph: "check"
            color: Theme.base
            visible: control.checked
        }
    }
    contentItem: Row {
        height: control.height
        leftPadding: control.indicator.width + control.spacing
        spacing: 6
        Text {
            text: control.text
            textFormat: Text.PlainText
            font.family: control.font.family
            font.pixelSize: 13
            color: Theme.text
            verticalAlignment: Text.AlignVCenter
            anchors.verticalCenter: parent.verticalCenter
        }
        Loader {
            active: !!control.help
            visible: active
            anchors.verticalCenter: parent.verticalCenter
            sourceComponent: HelpButton {
                objectName: control.objectName + "Help"
                explanation: control.help
            }
        }
    }
}
