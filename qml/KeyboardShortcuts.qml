import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

ColumnLayout {
    id: root
    spacing: 16
    property string recordingAction: ""
    readonly property bool recording: recordingAction.length > 0

    Label {
        text: Theme.t("shortcuts.title")
        color: Theme.text
        font.pixelSize: 20
        font.weight: Font.DemiBold
    }

    Rectangle {
        Layout.fillWidth: true
        implicitHeight: globalCard.implicitHeight + 36
        radius: 10
        color: Theme.surface
        border.width: 1
        border.color: Theme.separator
        ColumnLayout {
            id: globalCard
            anchors.fill: parent
            anchors.margins: 18
            spacing: 12

            RowLayout {
                Layout.fillWidth: true
                spacing: 10
                Label {
                    text: Theme.t("shortcuts.global.title")
                    color: Theme.text
                    font.pixelSize: 15
                    font.weight: Font.Medium
                    Layout.fillWidth: true
                }
                Label {
                    text: app.hotkeys.status
                    color: app.hotkeys.enabled && app.hotkeys.supported ? Theme.accent : Theme.muted
                    font.pixelSize: 12
                }
            }

            Label {
                text: (!app.hotkeys.supported && app.hotkeys.backend === "Wayland")
                    ? Theme.t("shortcuts.global.wayland")
                    : Theme.t("shortcuts.global.desc")
                color: Theme.muted
                font.pixelSize: 12
                wrapMode: Text.WordWrap
                Layout.fillWidth: true
            }

            RowLayout {
                Layout.fillWidth: true
                spacing: 12
                AppCheck {
                    objectName: "globalHotkeysEnabled"
                    text: Theme.t("shortcuts.global.enable")
                    enabled: app.hotkeys.supported
                    checked: app.hotkeys.enabled
                    onToggled: app.hotkeys.setEnabled(checked)
                    Layout.fillWidth: true
                }
                FlatButton {
                    text: Theme.t("shortcuts.global.reset")
                    glyph: "rotate-ccw"
                    outlined: true
                    onClicked: {
                        root.recordingAction = "";
                        app.hotkeys.resetDefaults();
                    }
                }
            }

            Rectangle { Layout.fillWidth: true; implicitHeight: 1; color: Theme.separator }

            // invisible key catcher active only while recording a global shortcut
            Item {
                id: keyCapture
                focus: root.recording
                Keys.onPressed: function(event) {
                    if (!root.recording) return;
                    event.accepted = true;
                    if (event.key === Qt.Key_Escape) {
                        root.recordingAction = "";
                        return;
                    }
                    const seq = app.hotkeys.formatKeyEvent(event.key, event.modifiers);
                    if (seq) {
                        app.hotkeys.setBinding(root.recordingAction, seq);
                        root.recordingAction = "";
                    }
                }
            }

            Repeater {
                model: app.hotkeys.actions
                delegate: RowLayout {
                    required property var modelData
                    readonly property bool isRecording: root.recordingAction === modelData.id
                    Layout.fillWidth: true
                    spacing: 10

                    ColumnLayout {
                        Layout.fillWidth: true
                        spacing: 2
                        Label {
                            text: Theme.t(modelData.labelKey) !== modelData.labelKey ? Theme.t(modelData.labelKey) : modelData.label
                            color: Theme.text
                            font.pixelSize: 13
                            elide: Text.ElideRight
                            Layout.fillWidth: true
                        }
                        Label {
                            visible: !!modelData.conflict
                            text: Theme.t("shortcuts.global.conflict")
                            color: Theme.danger
                            font.pixelSize: 11
                        }
                    }

                    FlatButton {
                        objectName: "hotkeyBind_" + modelData.id
                        text: isRecording
                            ? Theme.t("shortcuts.global.press")
                            : (modelData.shortcut || Theme.t("shortcuts.global.unbound"))
                        outlined: !isRecording
                        primary: isRecording
                        enabled: app.hotkeys.supported
                        Layout.minimumWidth: 150
                        onClicked: {
                            if (isRecording) {
                                root.recordingAction = "";
                            } else {
                                root.recordingAction = modelData.id;
                                keyCapture.forceActiveFocus();
                            }
                        }
                    }

                    FlatButton {
                        glyph: "x"
                        hint: Theme.t("common.clear")
                        enabled: app.hotkeys.supported && !!modelData.shortcut
                        onClicked: {
                            if (isRecording) root.recordingAction = "";
                            app.hotkeys.setBinding(modelData.id, "");
                        }
                    }
                }
            }
        }
    }

    Rectangle {
        Layout.fillWidth: true
        implicitHeight: shortcutsCard.implicitHeight + 36
        radius: 10
        color: Theme.surface
        border.width: 1
        border.color: Theme.separator
        ColumnLayout {
            id: shortcutsCard
            anchors.fill: parent
            anchors.margins: 18
            spacing: 12
            Label {
                text: Theme.t("shortcuts.inApp.title")
                color: Theme.text
                font.pixelSize: 15
                font.weight: Font.Medium
            }
            Label {
                text: Theme.t("shortcuts.inApp.desc")
                color: Theme.muted
                font.pixelSize: 12
                wrapMode: Text.WordWrap
                Layout.fillWidth: true
            }
            Rectangle { Layout.fillWidth: true; implicitHeight: 1; color: Theme.separator }
            Repeater {
                model: [
                    { keys: "Space", action: Theme.t("shortcuts.inApp.playPause") },
                    { keys: "Ctrl + Left / Right", action: Theme.t("shortcuts.inApp.prevNext") },
                    { keys: "Left / Right", action: Theme.t("shortcuts.inApp.seek") },
                    { keys: "Up / Down", action: Theme.t("shortcuts.inApp.volume") },
                    { keys: "M", action: Theme.t("shortcuts.inApp.mute") },
                    { keys: "Ctrl + J", action: Theme.t("shortcuts.inApp.queue") },
                    { keys: "Ctrl + K / Ctrl + F", action: Theme.t("shortcuts.inApp.search") },
                    { keys: "Esc", action: Theme.t("shortcuts.inApp.esc") },
                    { keys: "Ctrl + Click", action: Theme.t("shortcuts.inApp.toggleSelect") },
                    { keys: "Shift + Click", action: Theme.t("shortcuts.inApp.selectRange") },
                    { keys: "Ctrl + Shift + Click", action: Theme.t("shortcuts.inApp.addRange") },
                    { keys: "Ctrl + A", action: Theme.t("shortcuts.inApp.selectAll") }
                ]
                delegate: RowLayout {
                    required property var modelData
                    Layout.fillWidth: true
                    spacing: 16
                    Item {
                        Layout.preferredWidth: 170
                        Layout.minimumWidth: 170
                        implicitHeight: keyBadge.implicitHeight
                        Layout.alignment: Qt.AlignVCenter
                        Rectangle {
                            id: keyBadge
                            implicitWidth: keyLabel.implicitWidth + 18
                            implicitHeight: keyLabel.implicitHeight + 8
                            radius: 6
                            color: Qt.alpha(Theme.hover, 0.5)
                            border.width: 1
                            border.color: Theme.separator
                            Label {
                                id: keyLabel
                                anchors.centerIn: parent
                                text: modelData.keys
                                color: Theme.text
                                font.pixelSize: 12
                                font.weight: Font.Medium
                            }
                        }
                    }
                    Label {
                        text: modelData.action
                        color: Theme.muted
                        font.pixelSize: 12
                        wrapMode: Text.WordWrap
                        Layout.fillWidth: true
                        Layout.alignment: Qt.AlignVCenter
                    }
                }
            }
            Rectangle { Layout.fillWidth: true; implicitHeight: 1; color: Theme.separator }
            Label {
                text: Theme.t("shortcuts.inApp.footer")
                color: Theme.muted
                font.pixelSize: 12
                wrapMode: Text.WordWrap
                Layout.fillWidth: true
            }
        }
    }
}
