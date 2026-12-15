import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

AppDialog {
    id: infoDialog
    objectName: "songInfoDialog"
    required property var shell
    required property var loader
    parent: Overlay.overlay
    anchors.centerIn: parent
    width: shell ? Math.min(shell.width - 60, 560) : 560
    title: Theme.t("player.songInfo")
    standardButtons: Dialog.Close
    onClosed: if (shell && loader) shell.scheduleUnload(loader)
    ColumnLayout {
        width: parent.width
        spacing: 10
        Repeater {
            model: [{
                    "label": Theme.t("common.file"),
                    "key": "path"
                }, {
                    "label": Theme.t("common.album"),
                    "key": "album"
                }, {
                    "label": Theme.t("common.artistCreator"),
                    "key": "artist"
                }, {
                    "label": Theme.t("player.songInfo.sourceUploader"),
                    "key": "uploader"
                }, {
                    "label": Theme.t("player.songInfo.sourceTitle"),
                    "key": "videoTitle"
                }, {
                    "label": Theme.t("player.songInfo.sourceUrl"),
                    "key": "sourceUrl"
                }]
            Label {
                required property var modelData
                text: modelData.label + ": " + ((infoDialog.shell && infoDialog.shell.selectedTrack ? infoDialog.shell.selectedTrack[modelData.key] : "") || "—")
                Layout.fillWidth: true
                wrapMode: Text.WrapAnywhere
                color: Theme.text
            }
        }
    }
}
