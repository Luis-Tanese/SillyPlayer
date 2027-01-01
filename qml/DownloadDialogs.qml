import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

Item {
    id: container
    required property var shell
    required property var loader
    readonly property bool modalActive: downloadDialog.opened || duplicateDialog.opened
    function openDownload(details) {
        formatBox.currentIndex = 0;
        destination.text = app.settings.musicDir;
        downloadDialog.open();
    }
    function startDownload(again) {
        if (!shell) return;
        let result = online.enqueue(shell.downloadDetails, shell.downloadDetails.provider === "direct" || formatBox.currentIndex === 0 ? "Original" : "MP3", "best", destination.text, again);
        if (result.startsWith("duplicate:")) {
            shell.duplicatePath = result.slice(10);
            duplicateDialog.open();
        } else if (result) {
            downloadDialog.close();
        }
    }
    function maybeUnload() {
        if (!downloadDialog.opened && !duplicateDialog.opened && shell && loader) {
            shell.scheduleUnload(loader);
        }
    }
    AppDialog {
        id: downloadDialog
        objectName: "downloadDialog"
        parent: Overlay.overlay
        anchors.centerIn: parent
        width: container.shell ? Math.min(container.shell.width - 60, 510) : 510
        title: Theme.t("browse.download")
        standardButtons: Dialog.Cancel
        onClosed: container.maybeUnload()
        ColumnLayout {
            width: parent.width
            spacing: 12
            Label {
                text: (container.shell && container.shell.downloadDetails ? container.shell.downloadDetails.title : "") || ""
                color: Theme.text
                Layout.fillWidth: true
                elide: Text.ElideRight
            }
            AppCombo {
                id: formatBox
                visible: !(container.shell && container.shell.downloadDetails && container.shell.downloadDetails.provider === "direct")
                objectName: "downloadFormat"
                Layout.fillWidth: true
                model: [Theme.t("browse.format.original"), "MP3"]
            }
            Label {
                readonly property var details: container.shell ? container.shell.downloadDetails : ({})
                readonly property string streamQuality: online.streamQualityLabel(details)
                text: {
                    if (details.provider === "direct")
                        return Theme.t("browse.format.directDesc");
                    const base = formatBox.currentIndex === 0
                        ? Theme.t("browse.format.originalDesc")
                        : Theme.t("browse.format.mp3Desc");
                    return streamQuality ? (Theme.t("browse.format.source", {quality: streamQuality}) + "\n" + base) : base;
                }
                color: Theme.muted; font.pixelSize: Theme.fs(12); wrapMode: Text.Wrap; Layout.fillWidth: true
            }
            RowLayout {
                Layout.fillWidth: true
                AppField {
                    id: destination
                    Layout.fillWidth: true
                    placeholderText: Theme.t("browse.downloadFolder")
                }
                FlatButton {
                    glyph: "folder"
                    hint: Theme.t("browse.downloadFolderChoose")
                    onClicked: {
                        let p = app.chooseFolder(destination.text);
                        if (p)
                            destination.text = p;
                    }
                }
            }
        }
        footer: Item {
            implicitHeight: Theme.controlHeight + 28
            RowLayout {
                anchors.right: parent.right
                anchors.rightMargin: 24
                anchors.top: parent.top
                anchors.topMargin: 8
                spacing: 8
                FlatButton {
                    text: Theme.t("common.cancel")
                    onClicked: downloadDialog.close()
                }
                FlatButton {
                    objectName: "startDownload"
                    text: Theme.t("browse.download")
                    glyph: "download"
                    primary: true
                    onClicked: if (container.shell) container.shell.startDownload(false)
                }
            }
        }
    }
    AppDialog {
        id: duplicateDialog
        parent: Overlay.overlay
        anchors.centerIn: parent
        title: Theme.t("browse.duplicate.title")
        standardButtons: Dialog.Cancel
        onClosed: container.maybeUnload()
        ColumnLayout {
            Label {
                text: Theme.t("browse.duplicate.desc")
                color: Theme.text
            }
            RowLayout {
                FlatButton {
                    text: Theme.t("common.open")
                    onClicked: {
                        if (container.shell) app.openFile(container.shell.duplicatePath);
                        duplicateDialog.close();
                        downloadDialog.close();
                    }
                }
                FlatButton {
                    text: Theme.t("common.skip")
                    onClicked: {
                        duplicateDialog.close();
                        downloadDialog.close();
                    }
                }
                FlatButton {
                    text: Theme.t("browse.duplicate.again")
                    onClicked: {
                        duplicateDialog.close();
                        if (container.shell) container.shell.startDownload(true);
                    }
                }
            }
        }
    }
}
