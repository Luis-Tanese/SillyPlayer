import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

ColumnLayout {
    spacing: Theme.pageGap
    Label { text: Theme.t("settings.category.backup"); color: Theme.text; font.pixelSize: Theme.titleSize; font.weight: Font.DemiBold }
    Rectangle {
        Layout.fillWidth: true
        implicitHeight: backupCard.implicitHeight + Theme.cardPadding * 2
        radius: 10
        color: Theme.surface
        border.width: 1
        border.color: Theme.separator
        ColumnLayout {
            id: backupCard
            anchors.fill: parent
            anchors.margins: Theme.cardPadding
            spacing: 8
            RowLayout {
                Label { text: Theme.t("settings.backup.zipArchive"); color: Theme.text; font.pixelSize: Theme.fs(15); font.weight: Font.Medium }
                HelpButton { explanation: Theme.t("settings.backup.desc") }
            }
            Flow {
                Layout.fillWidth: true
                spacing: 10
                FlatButton { text: Theme.t("settings.backup.backupLibrary"); glyph: "archive"; outlined: true; enabled: !app.backup.busy; onClicked: app.backup.chooseBackup() }
                FlatButton { text: Theme.t("settings.backup.restoreLibrary"); glyph: "archive-restore"; outlined: true; enabled: !app.backup.busy; onClicked: app.backup.chooseRestore(app.settings.musicDir) }
            }
            Label {
                visible: app.backup.state !== "Idle"
                text: app.backup.message
                color: app.backup.state === "Failed" ? Theme.danger : Theme.muted
                font.pixelSize: Theme.fs(12)
                wrapMode: Text.WordWrap
                Layout.fillWidth: true
            }
            AppProgress {
                visible: app.backup.busy && app.backup.state !== "Backup ready" && app.backup.state !== "Restore ready"
                Layout.fillWidth: true
                indeterminate: app.backup.progress < 0
                value: Math.max(0, app.backup.progress)
            }
            Label {
                visible: app.backup.state === "Restore ready"
                readonly property int collCount: app.backup.preview.collections || 0
                text: Theme.t("settings.backup.restoreSummary", {
                    collections: Theme.t(collCount === 1 ? "common.collections.one" : "common.collections.other", {count: collCount}),
                    path: app.settings.musicDir
                })
                color: Theme.muted
                font.pixelSize: Theme.fs(12)
                wrapMode: Text.WordWrap
                Layout.fillWidth: true
            }
            Label {
                visible: (app.backup.state === "Backup ready" || app.backup.state === "Restore ready") && (app.backup.preview.omissions || []).length > 0
                text: (app.backup.preview.omissions || []).map(item => (item.title || item.id) + ": " + item.reason).join("\n")
                color: Theme.muted
                font.pixelSize: Theme.fs(12)
                wrapMode: Text.WordWrap
                Layout.fillWidth: true
            }
            Flow {
                Layout.fillWidth: true
                spacing: 10
                visible: app.backup.busy
                FlatButton {
                    visible: app.backup.state === "Backup ready" || app.backup.state === "Restore ready"
                    text: app.backup.state === "Backup ready" ? ((app.backup.preview.omissions || []).length ? Theme.t("settings.backup.backupAvailable") : Theme.t("settings.backup.createBackup")) : Theme.t("settings.backup.mergeLibrary")
                    glyph: "check"
                    primary: true
                    onClicked: app.backup.confirm()
                }
                FlatButton { text: Theme.t("common.cancel"); glyph: "x"; outlined: true; onClicked: app.backup.cancel() }
            }
        }
    }
}
