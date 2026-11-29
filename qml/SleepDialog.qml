import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

AppDialog {
    id: dialog
    parent: Overlay.overlay
    anchors.centerIn: parent
    width: Math.min(parent.width - 40, 430)
    title: Theme.t("player.sleepTimer")
    standardButtons: Dialog.Close
    ColumnLayout {
        width: parent.width
        spacing: 14
        Label {
            text: app.sleepTimer.active ? Theme.t("player.sleepTimer.remaining", {time: app.time(app.sleepTimer.remainingSeconds)}) : Theme.t("player.sleepTimer.pauseAfter")
            color: Theme.text
        }
        RowLayout {
            Repeater {
                model: [15, 30, 60]
                FlatButton { required property int modelData; text: modelData + "m"; onClicked: { app.sleepTimer.start(modelData); dialog.close(); } }
            }
        }
        RowLayout {
            Layout.fillWidth: true
            AppField {
                id: minutes
                text: "30"
                Layout.fillWidth: true
                validator: IntValidator { bottom: 1; top: 1440 }
                inputMethodHints: Qt.ImhDigitsOnly
                Accessible.name: Theme.t("player.sleepTimer.minutesField")
            }
            Label { text: Theme.t("common.minutes"); color: Theme.muted }
            FlatButton { text: Theme.t("common.start"); enabled: minutes.acceptableInput; onClicked: { app.sleepTimer.start(Number(minutes.text)); dialog.close(); } }
        }
        Label { text: Theme.t("player.sleepTimer.note"); color: Theme.muted; wrapMode: Text.WordWrap; Layout.fillWidth: true }
        FlatButton { text: Theme.t("player.sleepTimer.cancel"); visible: app.sleepTimer.active; glyph: "x"; onClicked: { app.sleepTimer.cancel(); dialog.close(); } }
    }
}
