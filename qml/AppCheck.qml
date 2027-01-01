import QtQuick
import QtQuick.Controls

CheckBox {
    id: control
    property string help: ""
    // let model-driven list rows avoid CheckBox::nextCheckState breaking declarative checked bindings
    property bool modelDriven: false
    nextCheckState: function() { return modelDriven ? checkState : (checked ? Qt.Unchecked : Qt.Checked); }
    spacing: 10
    // zero out Qt Controls default padding so the indicator and text sit dead-center with neighbor rows
    padding: 0
    leftPadding: 0
    rightPadding: 0
    topPadding: 0
    bottomPadding: 0
    implicitHeight: Math.max(Theme.controlHeight, checkText.implicitHeight + 10)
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
            id: checkText
            text: control.text
            textFormat: Text.PlainText
            font.family: control.font.family
            font.pixelSize: Theme.fs(13)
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
