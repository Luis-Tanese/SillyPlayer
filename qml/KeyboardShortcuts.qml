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
                text: "Playback shortcuts stay out of text fields and dialogs. Space and M control Browse audio when its player has focus; otherwise they control local music."
                color: Theme.muted
                font.pixelSize: 12
                wrapMode: Text.WordWrap
                Layout.fillWidth: true
            }
            Rectangle { Layout.fillWidth: true; implicitHeight: 1; color: Theme.separator }
            Repeater {
                model: [
                    { keys: "Space", action: "Play / pause" },
                    { keys: "Ctrl + Left / Right", action: "Previous / next local song" },
                    { keys: "Left / Right", action: "Seek back / forward 5 seconds · player focused" },
                    { keys: "Up / Down", action: "Volume up / down 5% · player focused" },
                    { keys: "M", action: "Mute / unmute" },
                    { keys: "Ctrl + J", action: "Open / close the local playback queue" },
                    { keys: "Ctrl + K / Ctrl + F", action: "Jump to the search bar" },
                    { keys: "Esc", action: "Dismiss a popup, dialog or queue; leave fullscreen or the expanded player; cancel a drag or song selection; return from Browse playback" },
                    { keys: "Ctrl + click", action: "Toggle a song in the selection" },
                    { keys: "Shift + click", action: "Select a range from the last selected song" },
                    { keys: "Ctrl + Shift + click", action: "Add a range to the selection" },
                    { keys: "Ctrl + A", action: "Select all matching songs · song list focused" }
                ]
                delegate: RowLayout {
                    required property var modelData
                    Layout.fillWidth: true
                    spacing: 16
                    Item {
                        Layout.preferredWidth: Math.min(180, parent.width * 0.36)
                        implicitHeight: keyBadge.implicitHeight
                        Layout.alignment: Qt.AlignTop
                        Rectangle {
                            id: keyBadge
                            implicitWidth: Math.min(parent.width, keyLabel.implicitWidth + 16)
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
                text: "Select songs enables checkboxes. Select all toggles to Deselect all when every matching song is selected. Hardware Play/Pause, Next and Previous use desktop media integration where supported."
                color: Theme.muted
                font.pixelSize: 12
                wrapMode: Text.WordWrap
                Layout.fillWidth: true
            }
        }
    }
}
