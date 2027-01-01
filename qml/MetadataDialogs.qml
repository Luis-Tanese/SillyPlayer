import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

Item {
    id: container
    required property var shell
    required property var loader
    readonly property bool modalActive: metadataDialog.opened || catalogueDialog.opened
    function openForTrack(t) {
        titleInput.text = t.title || "";
        artistInput.text = t.artist || "";
        albumInput.text = t.album || "";
        albumArtistInput.text = t.albumArtist || "";
        metadataDialog.coverPath = "";
        metadataDialog.open();
    }
    AppDialog {
        id: metadataDialog
        objectName: "metadataDialog"
        parent: Overlay.overlay
        anchors.centerIn: parent
        width: container.shell ? Math.min(container.shell.width - 60, 440) : 440
        title: Theme.t("player.metadata.title")
        standardButtons: Dialog.Save | Dialog.Cancel
        property string coverPath: ""
        ColumnLayout {
            width: parent.width
            spacing: 8
            Label {
                text: Theme.t("common.title")
                color: Theme.muted
            }
            RowLayout {
                Layout.fillWidth: true
                spacing: 6
                AppField {
                    id: titleInput
                    objectName: "metadataTitle"
                    Layout.fillWidth: true
                }
                FlatButton {
                    text: Theme.t("player.metadata.clean")
                    glyph: "sparkles"
                    hint: Theme.t("music.bulk.cleanTitlesHint")
                    enabled: app.cleanTitle(titleInput.text) !== titleInput.text
                    onClicked: titleInput.text = app.cleanTitle(titleInput.text)
                }
            }
            Label {
                text: Theme.t("common.artistCreator")
                color: Theme.muted
            }
            AppField {
                id: artistInput
                objectName: "metadataArtist"
                Layout.fillWidth: true
            }
            Label {
                text: Theme.t("common.album")
                color: Theme.muted
            }
            AppField {
                id: albumInput
                objectName: "metadataAlbum"
                Layout.fillWidth: true
            }
            Label {
                text: Theme.t("common.albumArtist")
                color: Theme.muted
            }
            AppField {
                id: albumArtistInput
                objectName: "metadataAlbumArtist"
                Layout.fillWidth: true
            }
            FlatButton {
                text: metadataDialog.coverPath ? Theme.t("music.bulk.artworkSelected") : Theme.t("player.metadata.changeArtwork")
                glyph: "image"
                onClicked: {
                    let path = app.chooseImage();
                    if (path)
                        metadataDialog.coverPath = path;
                }
            }
            FlatButton {
                objectName: "findMetadata"
                text: Theme.t("player.metadata.findTags")
                glyph: "search"
                onClicked: {
                    catalogueTitle.text = titleInput.text;
                    catalogueArtist.text = (artistInput.text === "Unknown artist" || artistInput.text === "Unknown Artist") ? "" : artistInput.text;
                    catalogueDialog.open();
                    catalogue.search(catalogueTitle.text, catalogueArtist.text);
                }
            }
        }
        onClosed: {
            catalogueDialog.close();
            catalogue.cancel();
            if (container.shell && container.loader) container.shell.scheduleUnload(container.loader);
        }
        onAccepted: if (container.shell && container.shell.selectedTrack) library.editTags(container.shell.selectedTrack.id, {
                "title": titleInput.text,
                "artist": artistInput.text,
                "album": albumInput.text,
                "albumArtist": albumArtistInput.text,
                "cover": coverPath
            })
    }
    AppDialog {
        id: catalogueDialog
        objectName: "catalogueDialog"
        parent: Overlay.overlay
        anchors.centerIn: parent
        width: container.shell ? Math.min(container.shell.width - 60, 660) : 660
        title: Theme.t("player.metadata.dialogTitle")
        standardButtons: Dialog.Close
        onClosed: catalogue.cancel()
        ColumnLayout {
            width: parent.width
            spacing: 10
            AppField {
                id: catalogueTitle
                objectName: "catalogueTitle"
                Layout.fillWidth: true
                placeholderText: Theme.t("player.metadata.songTitlePlaceholder")
                onAccepted: catalogue.search(text, catalogueArtist.text)
            }
            RowLayout {
                Layout.fillWidth: true
                AppField {
                    id: catalogueArtist
                    objectName: "catalogueArtist"
                    Layout.fillWidth: true
                    placeholderText: Theme.t("player.metadata.artistOptionalPlaceholder")
                    onAccepted: catalogue.search(catalogueTitle.text, text)
                }
                FlatButton {
                    objectName: "catalogueSearch"
                    text: Theme.t("common.search")
                    glyph: "search"
                    onClicked: catalogue.search(catalogueTitle.text, catalogueArtist.text)
                }
            }
            RowLayout {
                Layout.fillWidth: true
                AppBusy { running: catalogue.busy; visible: running; implicitWidth: 20; implicitHeight: 20 }
                Label {
                    text: catalogue.status
                    color: Theme.muted
                    Layout.fillWidth: true
                    wrapMode: Text.Wrap
                    font.pixelSize: Theme.fs(12)
                }
            }
            ListView {
                Layout.fillWidth: true
                Layout.preferredHeight: container.shell ? Math.min(280, container.shell.height - 300) : 280
                clip: true
                Component.onCompleted: Theme.tuneScroll(this)
                model: catalogue.results
                ScrollBar.vertical: ScrollBar {}
                delegate: ItemDelegate {
                    id: match
                    objectName: "catalogueMatch"
                    required property var modelData
                    width: ListView.view.width
                    height: Math.max(78, Math.round(78 * Math.max(1.0, Theme.fontScale)))
                    padding: 10
                    background: Rectangle { color: match.hovered ? Theme.hover : "transparent"; radius: 6 }
                    contentItem: Column {
                        spacing: 3
                        Label { width: parent.width; text: match.modelData.title + (match.modelData.version ? " · " + match.modelData.version : ""); color: Theme.text; elide: Text.ElideRight }
                        Label { width: parent.width; text: match.modelData.artist; color: Theme.muted; elide: Text.ElideRight; font.pixelSize: Theme.fs(12) }
                        Label { width: parent.width; text: (match.modelData.album || Theme.t("player.metadata.albumNotSpecified")) + (match.modelData.duration > 0 ? " · " + app.time(match.modelData.duration) : ""); color: Theme.muted; elide: Text.ElideRight; font.pixelSize: Theme.fs(12) }
                    }
                    onClicked: {
                        titleInput.text = modelData.title;
                        artistInput.text = modelData.artist;
                        albumInput.text = modelData.album;
                        albumArtistInput.text = modelData.albumArtist;
                        catalogueDialog.close();
                    }
                }
            }
            Label {
                text: Theme.t("player.metadata.reviewHint")
                color: Theme.muted
                font.pixelSize: Theme.fs(12)
            }
        }
    }
}
