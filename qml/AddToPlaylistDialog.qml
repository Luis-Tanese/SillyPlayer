import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

AppDialog {
    id: addDialog
    objectName: "addToPlaylistDialog"
    required property var shell
    required property var loader
    parent: Overlay.overlay
    anchors.centerIn: parent
    width: shell ? Math.min(shell.width - 40, 460) : 460
    title: Theme.t("music.bulk.addToPlaylist")
    standardButtons: Dialog.Close
    onClosed: if (shell && loader) shell.scheduleUnload(loader)
    property string pendingCreateName: ""
    property bool enteringCustomName: false
    onOpened: {
        playlistSearch.text = "";
        pendingCreateName = "";
        enteringCustomName = false;
        inlinePlaylistName.text = "";
    }
    ColumnLayout {
        width: parent.width; spacing: 10
        Label { text: (addDialog.shell && addDialog.shell.selectedTrack ? addDialog.shell.selectedTrack.title : "") || ""; color: Theme.muted; elide: Text.ElideRight; Layout.fillWidth: true }
        AppField {
            id: playlistSearch; search: true; placeholderText: Theme.t("music.bulk.findOrNamePlaylist"); Layout.fillWidth: true
            onTextChanged: if (addDialog.pendingCreateName) addDialog.pendingCreateName = ""
        }
        CollectionRow {
            Layout.fillWidth: true
            visible: !addDialog.pendingCreateName && !addDialog.enteringCustomName
            title: playlistSearch.text.trim() ? Theme.t("music.bulk.createPlaylistNamed", {name: playlistSearch.text.trim()}) : Theme.t("music.bulk.createPlaylist")
            subtitle: playlistSearch.text.trim() ? Theme.t("music.bulk.createPlaylistUseNameSingle") : Theme.t("music.bulk.createPlaylistHint")
            glyph: "plus"
            onClicked: {
                const typed = playlistSearch.text.trim();
                if (typed.length > 0) addDialog.pendingCreateName = typed;
                else { inlinePlaylistName.text = ""; addDialog.enteringCustomName = true; inlinePlaylistName.forceActiveFocus(); }
            }
        }
        Rectangle {
            Layout.fillWidth: true
            visible: !!addDialog.pendingCreateName
            implicitHeight: inlineConfirmCol.implicitHeight + 24
            radius: 10; color: Qt.alpha(Theme.accent, 0.08); border.width: 1; border.color: Qt.alpha(Theme.accent, 0.35)
            ColumnLayout {
                id: inlineConfirmCol
                anchors.fill: parent; anchors.margins: 12; spacing: 10
                Label {
                    text: Theme.t("music.bulk.createPlaylistConfirmSingle", {name: addDialog.pendingCreateName})
                    color: Theme.text; wrapMode: Text.WordWrap; Layout.fillWidth: true; font.weight: Font.Medium
                }
                RowLayout {
                    Layout.alignment: Qt.AlignRight; spacing: 8
                    FlatButton { text: Theme.t("music.bulk.editName"); onClicked: { inlinePlaylistName.text = addDialog.pendingCreateName; addDialog.pendingCreateName = ""; addDialog.enteringCustomName = true; inlinePlaylistName.forceActiveFocus(); } }
                    FlatButton { text: Theme.t("common.cancel"); onClicked: addDialog.pendingCreateName = "" }
                    FlatButton {
                        text: Theme.t("music.bulk.createAndAdd"); glyph: "check"; primary: true
                        onClicked: {
                            const id = app.createCollection(addDialog.pendingCreateName, "playlist");
                            addDialog.pendingCreateName = "";
                            if (id && addDialog.shell) addDialog.shell.insertTrack(id);
                        }
                    }
                }
            }
        }
        Rectangle {
            Layout.fillWidth: true
            visible: addDialog.enteringCustomName
            implicitHeight: inlineCreateCol.implicitHeight + 24
            radius: 10; color: Theme.surface; border.width: 1; border.color: Theme.separator
            ColumnLayout {
                id: inlineCreateCol
                anchors.fill: parent; anchors.margins: 12; spacing: 10
                AppField {
                    id: inlinePlaylistName; placeholderText: Theme.t("music.bulk.newPlaylistName"); Layout.fillWidth: true
                    onAccepted: if (text.trim().length > 0) {
                        const id = app.createCollection(text.trim(), "playlist");
                        addDialog.enteringCustomName = false;
                        if (id && addDialog.shell) addDialog.shell.insertTrack(id);
                    }
                }
                RowLayout {
                    Layout.alignment: Qt.AlignRight; spacing: 8
                    FlatButton { text: Theme.t("common.cancel"); onClicked: addDialog.enteringCustomName = false }
                    FlatButton {
                        text: Theme.t("music.bulk.createAndAdd"); glyph: "check"; primary: true
                        enabled: inlinePlaylistName.text.trim().length > 0
                        onClicked: {
                            const id = app.createCollection(inlinePlaylistName.text.trim(), "playlist");
                            addDialog.enteringCustomName = false;
                            if (id && addDialog.shell) addDialog.shell.insertTrack(id);
                        }
                    }
                }
            }
        }
        ListView {
            Layout.fillWidth: true; Layout.preferredHeight: addDialog.shell ? Math.max(80, Math.min(300, addDialog.shell.height - 380)) : 260
            clip: true
            Component.onCompleted: Theme.tuneScroll(this)
            model: {
                if (!addDialog.visible) return [];
                const editable = app.collections.filter(c => c.kind === "playlist" || c.kind === "custom");
                const pinned = editable.filter(c => !!c.pinned);
                const rest = editable.filter(c => !c.pinned);
                return pinned.concat([{id:"liked", name:Theme.t("music.likedSongs"), kind:"liked", count:library.likedCount}], rest)
                    .filter(c => c.name.toLowerCase().includes(playlistSearch.text.toLowerCase()));
            }
            ScrollBar.vertical: ScrollBar {}
            delegate: CollectionRow {
                required property var modelData
                width: ListView.view.width
                title: modelData.name; cover: modelData.cover || ""; glyph: modelData.kind === "liked" ? "heart" : "list-music"
                pinned: !!modelData.pinned
                subtitle: {
                    const tid = addDialog.shell && addDialog.shell.selectedTrack ? addDialog.shell.selectedTrack.id : "";
                    return Theme.t((modelData.count || 0) === 1 ? "common.songs.one" : "common.songs.other", {count: modelData.count || 0}) + (tid && app.collectionContains(modelData.id, tid) ? " · " + Theme.t("music.alreadyAdded") : "");
                }
                onClicked: if (addDialog.shell) addDialog.shell.insertTrack(modelData.id)
            }
            Label { anchors.centerIn: parent; text: Theme.t("music.empty.noMatchPlaylists"); visible: parent.count === 0; color: Theme.muted }
        }
    }
}
