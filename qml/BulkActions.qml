import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

Item {
    id: actions
    objectName: "bulkActions"
    required property var musicPane
    required property var shell
    property var pendingRows: []
    property string failureText: ""
    property var cleanPreview: []
    property int pendingAsyncOps: 0
    property bool modalActive: picker.opened || trashConfirm.opened || failures.opened || batchTagsDialog.opened || cleanTitlesDialog.opened
    readonly property bool keepAlive: modalActive || pendingAsyncOps > 0
    onModalActiveChanged: {
        if (!modalActive) {
            pendingRows = [];
            cleanPreview = [];
        }
    }
    function ids() { return pendingRows.filter(t => t && t.id).map(t => t.id); }
    function report(result, verb) {
        if (!result) return false;
        if (result.status === "error") {
            failureText = result.message || Theme.t("common.couldNotSave");
            failures.open();
            return false;
        }
        const count = result.added === undefined ? (result.removed || 0) : result.added;
        if (musicPane)
            musicPane.resultMessage = count + " " + verb + (result.skipped ? " · " + Theme.t("music.bulk.skipped", {count: result.skipped}) : "");
        return true;
    }
    function run(action) {
        pendingRows = (musicPane && musicPane.selectedRows) ? musicPane.selectedRows.slice() : [];
        if (!pendingRows.length) return;
        if (action === "playlist") { search.text = ""; picker.open(); }
        else if (action === "next" || action === "queue") {
            report(app.queueTracks(ids(), action === "next"), Theme.t("music.bulk.queued"));
            pendingRows = [];
        } else if (action === "remove") {
            const result = musicPane.collectionId === "liked" ? app.unlikeTracks(ids()) : app.removeMembers(musicPane.collectionId, pendingRows.filter(t => t && t.memberId).map(t => t.memberId));
            report(result, Theme.t("music.bulk.removedFromCollection"));
            pendingRows = [];
        } else if (action === "library") {
            const result = app.removeLibraryTracks(ids());
            if (report(result, Theme.t("music.bulk.removedFromLibrary")) && result && result.failures && result.failures.length) {
                failureText = result.failures.map(f => f.id + ": " + f.error).join("\n"); failures.open();
            }
            pendingRows = [];
        } else if (action === "editTags") {
            batchArtist.text = "";
            batchAlbum.text = "";
            batchAlbumArtist.text = "";
            batchTagsDialog.coverPath = "";
            batchTagsDialog.open();
        } else if (action === "cleanTitles") {
            const changes = [];
            const seen = ({});
            for (const row of pendingRows) {
                if (!row || !row.id || seen[row.id]) continue;
                seen[row.id] = true;
                const oldTitle = row.title || "";
                const cleaned = app.cleanTitle(oldTitle);
                if (cleaned && cleaned !== oldTitle) changes.push({id: row.id, before: oldTitle, after: cleaned});
            }
            cleanPreview = changes;
            if (!changes.length) {
                if (musicPane) musicPane.resultMessage = Theme.t("music.bulk.alreadyClean");
                pendingRows = [];
                return;
            }
            cleanTitlesDialog.open();
        } else if (action === "trash") trashConfirm.open();
    }
    function addTo(collection, policy) {
        const result = app.addTracksToCollection(collection, ids(), policy || "auto");
        if (report(result, Theme.t("music.bulk.added"))) picker.close();
    }
    Connections {
        target: app
        function onBatchTrashFinished(result) {
            actions.pendingAsyncOps = Math.max(0, actions.pendingAsyncOps - 1);
            if (!result) return;
            const okList = result.successful || [];
            const failList = result.failures || [];
            const n = okList.length;
            if (actions.musicPane)
                actions.musicPane.resultMessage = Theme.t(n === 1 ? "music.bulk.movedToTrash.one" : "music.bulk.movedToTrash.other", {count: n}) + (failList.length ? " · " + Theme.t("music.bulk.failed", {count: failList.length}) : "");
            if (failList.length) {
                actions.failureText = failList.map(f => (f.title || f.id || "Library") + ": " + f.error).join("\n\n");
                failures.open();
            }
            if (!app.current.id && actions.shell) actions.shell.expanded = false;
        }
    }
    Connections {
        target: library
        function onBatchEditFinished(result) {
            actions.pendingAsyncOps = Math.max(0, actions.pendingAsyncOps - 1);
            if (!result) return;
            if (actions.musicPane)
                actions.musicPane.resultMessage = result.message || Theme.t("music.bulk.tagsUpdated");
            if (result.failures && result.failures.length) {
                actions.failureText = result.failures.map(f => (f.title || f.id || "Library") + ": " + f.error).join("\n\n");
                failures.open();
            }
        }
    }
    AppDialog {
        id: picker
        objectName: "bulkPlaylistDialog"
        parent: Overlay.overlay
        anchors.centerIn: parent
        width: Math.min((actions.shell ? actions.shell.width : 900) - 40, 460)
        title: Theme.t("music.bulk.addToPlaylist")
        standardButtons: Dialog.Close
        property string pendingCreateName: ""
        property bool enteringCustomName: false
        onOpened: { search.text = ""; pendingCreateName = ""; enteringCustomName = false; customPlaylistName.text = ""; }
        ColumnLayout {
            width: parent.width; spacing: 10
            Label { text: Theme.t(actions.pendingRows.length === 1 ? "common.selectedSongs.one" : "common.selectedSongs.other", {count: actions.pendingRows.length}); color: Theme.muted }
            AppField {
                id: search; search: true; placeholderText: Theme.t("music.bulk.findOrNamePlaylist"); Layout.fillWidth: true
                onTextChanged: if (picker.pendingCreateName) picker.pendingCreateName = ""
            }
            CollectionRow {
                Layout.fillWidth: true
                visible: !picker.pendingCreateName && !picker.enteringCustomName
                title: search.text.trim() ? Theme.t("music.bulk.createPlaylistNamed", {name: search.text.trim()}) : Theme.t("music.bulk.createPlaylist")
                subtitle: search.text.trim() ? Theme.t("music.bulk.createPlaylistUseName") : Theme.t("music.bulk.createPlaylistHint")
                glyph: "plus"
                onClicked: {
                    const typed = search.text.trim();
                    if (typed.length > 0) picker.pendingCreateName = typed;
                    else { customPlaylistName.text = ""; picker.enteringCustomName = true; customPlaylistName.forceActiveFocus(); }
                }
            }
            Rectangle {
                Layout.fillWidth: true
                visible: !!picker.pendingCreateName
                implicitHeight: confirmCreateCol.implicitHeight + 24
                radius: 10; color: Qt.alpha(Theme.accent, 0.08); border.width: 1; border.color: Qt.alpha(Theme.accent, 0.35)
                ColumnLayout {
                    id: confirmCreateCol
                    anchors.fill: parent; anchors.margins: 12; spacing: 10
                    Label {
                        text: Theme.t(actions.pendingRows.length === 1 ? "music.bulk.createPlaylistConfirm.one" : "music.bulk.createPlaylistConfirm.other", {name: picker.pendingCreateName, count: actions.pendingRows.length})
                        color: Theme.text; wrapMode: Text.WordWrap; Layout.fillWidth: true; font.weight: Font.Medium
                    }
                    RowLayout {
                        Layout.alignment: Qt.AlignRight; spacing: 8
                        FlatButton { text: Theme.t("music.bulk.editName"); onClicked: { customPlaylistName.text = picker.pendingCreateName; picker.pendingCreateName = ""; picker.enteringCustomName = true; customPlaylistName.forceActiveFocus(); } }
                        FlatButton { text: Theme.t("common.cancel"); onClicked: picker.pendingCreateName = "" }
                        FlatButton {
                            text: Theme.t("music.bulk.createAndAdd"); glyph: "check"; primary: true
                            onClicked: {
                                const id = app.createCollection(picker.pendingCreateName, "playlist");
                                picker.pendingCreateName = "";
                                if (id) actions.addTo(id, "auto");
                            }
                        }
                    }
                }
            }
            Rectangle {
                Layout.fillWidth: true
                visible: picker.enteringCustomName
                implicitHeight: customCreateCol.implicitHeight + 24
                radius: 10; color: Theme.surface; border.width: 1; border.color: Theme.separator
                ColumnLayout {
                    id: customCreateCol
                    anchors.fill: parent; anchors.margins: 12; spacing: 10
                    AppField {
                        id: customPlaylistName; placeholderText: Theme.t("music.bulk.newPlaylistName"); Layout.fillWidth: true
                        onAccepted: if (text.trim().length > 0) {
                            const id = app.createCollection(text.trim(), "playlist");
                            picker.enteringCustomName = false;
                            if (id) actions.addTo(id, "auto");
                        }
                    }
                    RowLayout {
                        Layout.alignment: Qt.AlignRight; spacing: 8
                        FlatButton { text: Theme.t("common.cancel"); onClicked: picker.enteringCustomName = false }
                        FlatButton {
                            text: Theme.t("music.bulk.createAndAdd"); glyph: "check"; primary: true
                            enabled: customPlaylistName.text.trim().length > 0
                            onClicked: {
                                const id = app.createCollection(customPlaylistName.text.trim(), "playlist");
                                picker.enteringCustomName = false;
                                if (id) actions.addTo(id, "auto");
                            }
                        }
                    }
                }
            }
            ListView {
                Layout.fillWidth: true; Layout.preferredHeight: Math.max(80, Math.min(300, (actions.shell ? actions.shell.height : 700) - 360)); clip: true
                Component.onCompleted: Theme.tuneScroll(this)
                model: {
                    if (!picker.visible) return [];
                    const editable = (app.collections || []).filter(c => c && (c.kind === "playlist" || c.kind === "custom"));
                    const pinned = editable.filter(c => !!c.pinned);
                    const rest = editable.filter(c => !c.pinned);
                    return pinned.concat([{id:"liked",name:Theme.t("music.likedSongs"),kind:"liked",count:library.likedCount}], rest)
                        .filter(c => (c.name || "").toLowerCase().includes(search.text.toLowerCase()));
                }
                ScrollBar.vertical: ScrollBar {}
                delegate: CollectionRow {
                    required property var modelData
                    width: ListView.view.width
                    title: modelData.name; cover: modelData.cover || ""; glyph: modelData.kind === "liked" ? "heart" : "list-music"
                    pinned: !!modelData.pinned
                    subtitle: Theme.t((modelData.count || 0) === 1 ? "common.songs.one" : "common.songs.other", {count: modelData.count || 0})
                    onClicked: actions.addTo(modelData.id, "auto")
                }
                Label { anchors.centerIn: parent; text: Theme.t("music.empty.noMatchPlaylists"); visible: parent.count === 0; color: Theme.muted }
            }
        }
    }
    AppDialog {
        id: trashConfirm
        objectName: "bulkTrashDialog"
        parent: Overlay.overlay; anchors.centerIn: parent
        width: Math.min((actions.shell ? actions.shell.width : 900) - 40, 460)
        title: Theme.t("music.bulk.trashTitle"); standardButtons: Dialog.Cancel
        ColumnLayout {
            width: parent.width; spacing: 14
            Label {
                text: {
                    const paths = ({}); actions.pendingRows.forEach(t => { if (t && t.path) paths[t.path] = true; });
                    const entries = actions.pendingRows.length;
                    const files = Object.keys(paths).length;
                    return Theme.t(entries === 1 ? "common.entries.one" : "common.entries.other", {count: entries}) + " · " + Theme.t(files === 1 ? "common.audioFiles.one" : "common.audioFiles.other", {count: files});
                }
                color: Theme.text; wrapMode: Text.Wrap; Layout.fillWidth: true
            }
            Label { text: Theme.t("music.bulk.trashNote"); color: Theme.muted; wrapMode: Text.Wrap; Layout.fillWidth: true }
            FlatButton {
                objectName: "confirmBulkTrash"; text: Theme.t("music.bulk.moveToTrash"); glyph: "trash-2"; Layout.alignment: Qt.AlignRight
                enabled: !library.trashing
                onClicked: {
                    const n = actions.pendingRows.length;
                    if (app.trashTracks(actions.ids())) {
                        actions.pendingAsyncOps += 1;
                        trashConfirm.close();
                        if (actions.musicPane) actions.musicPane.resultMessage = Theme.t(n === 1 ? "music.bulk.movingToTrash.one" : "music.bulk.movingToTrash.other", {count: n});
                    }
                }
            }
        }
    }
    AppDialog {
        id: batchTagsDialog
        objectName: "bulkEditTagsDialog"
        parent: Overlay.overlay; anchors.centerIn: parent
        width: Math.min((actions.shell ? actions.shell.width : 900) - 40, 460)
        title: Theme.t("music.bulk.editTags")
        standardButtons: Dialog.Save | Dialog.Cancel
        property string coverPath: ""
        readonly property bool hasChanges: batchArtist.text.trim().length > 0 ||
                                           batchAlbum.text.trim().length > 0 ||
                                           batchAlbumArtist.text.trim().length > 0 ||
                                           batchTagsDialog.coverPath.length > 0
        onOpened: {
            const saveBtn = batchTagsDialog.standardButton(Dialog.Save);
            if (saveBtn) saveBtn.enabled = Qt.binding(() => batchTagsDialog.hasChanges);
        }
        ColumnLayout {
            width: parent.width; spacing: 8
            Label { text: Theme.t("music.bulk.editTagsHint", {count: actions.pendingRows.length}); color: Theme.muted; wrapMode: Text.Wrap; Layout.fillWidth: true; font.pixelSize: Theme.fs(12) }
            Label { text: Theme.t("common.artistCreator"); color: Theme.muted }
            AppField { id: batchArtist; placeholderText: Theme.t("common.keepExisting"); Layout.fillWidth: true }
            Label { text: Theme.t("common.album"); color: Theme.muted }
            AppField { id: batchAlbum; placeholderText: Theme.t("common.keepExisting"); Layout.fillWidth: true }
            Label { text: Theme.t("common.albumArtist"); color: Theme.muted }
            AppField { id: batchAlbumArtist; placeholderText: Theme.t("common.keepExisting"); Layout.fillWidth: true }
            FlatButton {
                text: batchTagsDialog.coverPath ? Theme.t("music.bulk.artworkSelected") : Theme.t("music.bulk.setSharedArtwork")
                glyph: "image"
                onClicked: {
                    const p = app.chooseImage();
                    if (p) batchTagsDialog.coverPath = p;
                }
            }
        }
        onAccepted: {
            const tags = ({});
            if (batchArtist.text.trim().length > 0) tags.artist = batchArtist.text.trim();
            if (batchAlbum.text.trim().length > 0) tags.album = batchAlbum.text.trim();
            if (batchAlbumArtist.text.trim().length > 0) tags.albumArtist = batchAlbumArtist.text.trim();
            if (batchTagsDialog.coverPath) tags.cover = batchTagsDialog.coverPath;
            if (!Object.keys(tags).length) return;
            const n = actions.pendingRows.length;
            if (library.editTagsBatch(actions.ids(), tags)) {
                actions.pendingAsyncOps += 1;
                if (actions.musicPane)
                    actions.musicPane.resultMessage = Theme.t(n === 1 ? "music.bulk.updatingTags.one" : "music.bulk.updatingTags.other", {count: n});
            }
        }
    }
    AppDialog {
        id: cleanTitlesDialog
        objectName: "bulkCleanTitlesDialog"
        parent: Overlay.overlay; anchors.centerIn: parent
        width: Math.min((actions.shell ? actions.shell.width : 900) - 40, 520)
        title: Theme.t("music.bulk.cleanTitlesTitle")
        standardButtons: Dialog.Cancel
        ColumnLayout {
            width: parent.width; spacing: 10
            Label {
                text: Theme.t(actions.pendingRows.length === 1 ? "music.bulk.cleanTitlesDesc.one" : "music.bulk.cleanTitlesDesc.other", {clean: actions.cleanPreview.length, total: actions.pendingRows.length})
                color: Theme.text; wrapMode: Text.Wrap; Layout.fillWidth: true
            }
            ScrollView {
                Layout.fillWidth: true; Layout.preferredHeight: Math.min(220, Math.min(20, actions.cleanPreview.length) * 42 + (actions.cleanPreview.length > 20 ? 24 : 8))
                clip: true; contentWidth: availableWidth
                onContentItemChanged: Theme.tuneScroll(this)
                Component.onCompleted: Theme.tuneScroll(this)
                ColumnLayout {
                    width: parent.width; spacing: 6
                    Repeater {
                        model: actions.cleanPreview.slice(0, 20)
                        ColumnLayout {
                            id: cleanRow
                            required property var modelData
                            Layout.fillWidth: true; spacing: 1
                            Label { text: cleanRow.modelData.before; color: Theme.muted; font.pixelSize: Theme.fs(11); elide: Text.ElideRight; Layout.fillWidth: true }
                            Label { text: "→ " + cleanRow.modelData.after; color: Theme.accent; font.pixelSize: Theme.fs(12); elide: Text.ElideRight; Layout.fillWidth: true }
                        }
                    }
                    Label {
                        visible: actions.cleanPreview.length > 20
                        text: "... and " + (actions.cleanPreview.length - 20) + " more"
                        color: Theme.muted
                        font.pixelSize: Theme.fs(11)
                        Layout.fillWidth: true
                    }
                }
            }
            FlatButton {
                text: Theme.t(actions.cleanPreview.length === 1 ? "music.bulk.cleanButton.one" : "music.bulk.cleanButton.other", {count: actions.cleanPreview.length})
                glyph: "sparkles"; primary: true; Layout.alignment: Qt.AlignRight
                onClicked: {
                    const n = actions.cleanPreview.length;
                    const idsToClean = actions.cleanPreview.map(c => c.id);
                    if (library.cleanTitles(idsToClean)) {
                        actions.pendingAsyncOps += 1;
                        if (actions.musicPane)
                            actions.musicPane.resultMessage = Theme.t(n === 1 ? "music.bulk.cleaningTitles.one" : "music.bulk.cleaningTitles.other", {count: n});
                    }
                    cleanTitlesDialog.close();
                }
            }
        }
    }
    AppDialog {
        id: failures
        objectName: "bulkFailureDialog"
        parent: Overlay.overlay; anchors.centerIn: parent
        width: Math.min((actions.shell ? actions.shell.width : 900) - 40, 520)
        title: Theme.t("music.bulk.someChangesFailed"); standardButtons: Dialog.Close
        ScrollView {
            width: parent.width; height: Math.max(80, Math.min(280, (actions.shell ? actions.shell.height : 700) - 220)); clip: true; contentWidth: availableWidth
            onContentItemChanged: Theme.tuneScroll(this)
            Component.onCompleted: Theme.tuneScroll(this)
            Label { width: parent.width; text: actions.failureText; wrapMode: Text.Wrap; color: Theme.text }
        }
    }
}
