import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

ColumnLayout {
    id: root
    spacing: Theme.pageGap
    property string recordingAction: ""
    readonly property bool recording: recordingAction.length > 0

    Label {
        text: Theme.t("shortcuts.title")
        color: Theme.text
        font.pixelSize: Theme.titleSize
        font.weight: Font.DemiBold
    }

    Rectangle {
        Layout.fillWidth: true
        implicitHeight: globalCard.implicitHeight + Theme.cardPadding * 2
        radius: 10
        color: Theme.surface
        border.width: 1
        border.color: Theme.separator
        ColumnLayout {
            id: globalCard
            anchors.fill: parent
            anchors.margins: Theme.cardPadding
            spacing: 8

            RowLayout {
                Layout.fillWidth: true
                spacing: 10
                Label {
                    text: Theme.t("shortcuts.global.title")
                    color: Theme.text
                    font.pixelSize: Theme.fs(15)
                    font.weight: Font.Medium
                }
                HelpButton { explanation: Theme.t("shortcuts.global.desc") }
                Item { Layout.fillWidth: true }
                Label {
                    text: app.hotkeys.status
                    color: app.hotkeys.enabled && app.hotkeys.supported ? Theme.accent : Theme.muted
                    font.pixelSize: Theme.fs(12)
                }
            }

            Label {
                visible: !app.hotkeys.supported && app.hotkeys.backend === "Wayland"
                text: Theme.t("shortcuts.global.wayland")
                color: Theme.muted
                font.pixelSize: Theme.fs(12)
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
                onActiveFocusChanged: if (!activeFocus && root.recording) root.recordingAction = ""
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
                            font.pixelSize: Theme.fs(13)
                            elide: Text.ElideRight
                            Layout.fillWidth: true
                        }
                        Label {
                            visible: !!modelData.conflict
                            text: Theme.t("shortcuts.global.conflict")
                            color: Theme.danger
                            font.pixelSize: Theme.fs(11)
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
        implicitHeight: shortcutsCard.implicitHeight + Theme.cardPadding * 2
        radius: 10
        color: Theme.surface
        border.width: 1
        border.color: Theme.separator
        ColumnLayout {
            id: shortcutsCard
            anchors.fill: parent
            anchors.margins: Theme.cardPadding
            spacing: 8
            RowLayout {
                Label { text: Theme.t("shortcuts.inApp.title"); color: Theme.text; font.pixelSize: Theme.fs(15); font.weight: Font.Medium }
                HelpButton { explanation: Theme.t("shortcuts.inApp.desc") + " " + Theme.t("shortcuts.inApp.footer") }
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
                    { keys: "Ctrl + A", action: Theme.t("shortcuts.inApp.selectAll") },
                    { keys: "Ctrl + Alt + P", action: Theme.t("shortcuts.inApp.privateMode") }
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
                                font.pixelSize: Theme.fs(12)
                                font.weight: Font.Medium
                            }
                        }
                    }
                    Label {
                        text: modelData.action
                        color: Theme.muted
                        font.pixelSize: Theme.fs(12)
                        wrapMode: Text.WordWrap
                        Layout.fillWidth: true
                        Layout.alignment: Qt.AlignVCenter
                    }
                }
            }
        }
    }
}
