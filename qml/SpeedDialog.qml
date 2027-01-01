import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

AppDialog {
    id: speedDialog
    objectName: "speedDialog"
    required property var shell
    required property var loader
    parent: Overlay.overlay
    anchors.centerIn: parent
    width: shell ? Math.min(shell.width - 40, 400) : 400
    property string trackId: ""
    property bool dirty: false
    function openForTrack(saved) {
        if (!saved || !saved.id) return;
        commit();
        trackId = saved.id;
        rate.value = saved.speed || 1.0;
        nightcore.checked = !!saved.nightcore;
        dirty = false;
        open();
    }
    function commit() {
        speedPreview.stop();
        if (!dirty) return;
        dirty = false;
        app.applyTrackSpeed(trackId, rate.value, nightcore.checked);
    }
    Timer {
        id: speedPreview
        interval: 80
        onTriggered: app.previewTrackSpeed(speedDialog.trackId, rate.value, nightcore.checked)
    }
    onClosed: { commit(); if (shell && loader) shell.scheduleUnload(loader); }
    title: Theme.t("player.speed")
    standardButtons: Dialog.Close
    ColumnLayout {
        width: parent.width
        spacing: 12
        Label {
            text: Theme.t("player.speed.note"); color: Theme.muted; font.pixelSize: Theme.fs(12)
            Layout.fillWidth: true
        }
        GridLayout {
            columns: 3
            Layout.fillWidth: true
            Repeater {
                model: [0.5, 0.75, 1, 1.25, 1.5, 2]
                FlatButton {
                    required property real modelData
                    Layout.fillWidth: true
                    Layout.minimumWidth: 0
                    checked: Math.abs(modelData - rate.value) < 0.005
                    objectName: "speedPreset"
                    text: modelData.toFixed(2) + "×"
                    onClicked: {
                        rate.value = modelData;
                        speedDialog.dirty = true;
                        speedDialog.commit();
                    }
                }
            }
        }
        AppSlider {
            id: rate
            objectName: "songSpeedSlider"
            decimals: 2
            suffix: "×"
            from: 0.5
            to: 2
            stepSize: 0.01
            Layout.fillWidth: true
            value: 1.0
            onMoved: {
                speedDialog.dirty = true;
                if (pressed) { if (!speedPreview.running) speedPreview.start(); }
                else speedDialog.commit();
            }
            onPressedChanged: if (!pressed) speedDialog.commit()
        }
        AppField {
            id: speedInput
            validator: DoubleValidator {
                bottom: 0.5
                top: 2
                decimals: 2
                locale: "C"
            }
            Binding {
                target: speedInput
                property: "text"
                value: rate.value.toFixed(2)
                when: !speedInput.activeFocus
                restoreMode: Binding.RestoreNone
            }
            onEditingFinished: {
                const n = Number(text);
                if (n >= 0.5 && n <= 2) {
                    rate.value = n;
                    speedDialog.dirty = true;
                    speedDialog.commit();
                }
            }
            Layout.preferredWidth: 90
            Accessible.name: Theme.t("player.speed")
        }
        AppCheck {
            id: nightcore
            help: Theme.t("player.speed.pitchHelp")
            text: rate.value < 1 ? Theme.t("player.speed.daycore") : Theme.t("player.speed.nightcore")
            checked: false
            onToggled: { speedDialog.dirty = true; speedDialog.commit(); }
        }
    }
}
