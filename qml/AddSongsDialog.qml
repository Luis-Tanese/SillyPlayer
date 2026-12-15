import QtQuick
import QtQuick.Controls
import QtQuick.Layouts
import SillyPlayer 1.0

AppDialog {
    id: addSongsDialog
    objectName: "addSongsDialog"
    required property var shell
    required property var loader
    parent: Overlay.overlay
    anchors.centerIn: parent; width: shell ? Math.min(shell.width - 40, 470) : 470
    padding: 16; topPadding: 4; bottomPadding: 12
    title: Theme.t("music.addSongs")
    property var selectedIds: ({})
    property int anchorIndex: -1
    property string feedback: ""
    property string appliedSearch: ""
    function openFresh() {
        selectedIds = ({});
        anchorIndex = -1;
        feedback = "";
        addSongSearch.text = "";
        open();
    }
    onClosed: if (shell && loader) shell.scheduleUnload(loader)
    Timer { id: addSongsSearchDelay; interval: 120; onTriggered: addSongsDialog.appliedSearch = addSongSearch.text.toLowerCase() }
    onOpened: { appliedSearch = addSongSearch.text.toLowerCase(); }
    readonly property var filteredTracks: {
        if (!visible) return [];
        const all = library.tracks;
        if (!appliedSearch) return all;
        return all.filter(t => ((t.title || "") + " " + (t.artist || "")).toLowerCase().includes(appliedSearch));
    }
    function toggle(index, modifiers) {
        if (index < 0 || index >= filteredTracks.length) return;
        let ids = Object.assign({}, selectedIds);
        if ((modifiers & Qt.ShiftModifier) && anchorIndex >= 0) {
            for (let i = Math.min(index, anchorIndex); i <= Math.max(index, anchorIndex); ++i) ids[filteredTracks[i].id] = true;
        } else {
            const id = filteredTracks[index].id;
            if (ids[id]) delete ids[id]; else ids[id] = true;
            anchorIndex = index;
        }
        selectedIds = ids;
        feedback = "";
    }
    ColumnLayout {
        width: parent.width; spacing: 10
        AppField { id: addSongSearch; objectName: "addSongSearch"; search: true; placeholderText: Theme.t("music.search.library"); Layout.fillWidth: true; onTextChanged: { addSongsDialog.anchorIndex = -1; addSongsSearchDelay.restart(); } }
        ListView {
            id: songChoices
            Layout.fillWidth: true; Layout.preferredHeight: Theme.rowHeight * Math.max(1, Math.min(5, library.trackCount, Math.floor(((addSongsDialog.shell ? addSongsDialog.shell.height : 700) - 210) / Theme.rowHeight))); clip: true
            cacheBuffer: 160
            Component.onCompleted: Theme.tuneScroll(this)
            model: StableListModel { rows: addSongsDialog.filteredTracks }
            ScrollBar.vertical: ScrollBar {}
            Keys.onPressed: event => {
                if (event.key === Qt.Key_Space && currentIndex >= 0) {
                    addSongsDialog.toggle(currentIndex, event.modifiers); event.accepted = true;
                }
                if (event.key === Qt.Key_A && (event.modifiers & Qt.ControlModifier)) {
                    let ids = Object.assign({}, addSongsDialog.selectedIds);
                    addSongsDialog.filteredTracks.forEach(t => ids[t.id] = true);
                    addSongsDialog.selectedIds = ids; event.accepted = true;
                }
            }
            delegate: CollectionRow {
                required property var record
                required property int index
                width: ListView.view.width; title: record.title; cover: record.art || ""
                selectable: true; selected: !!addSongsDialog.selectedIds[record.id]
                subtitle: record.artist || Theme.t("common.unknownArtist")
                onClicked: { songChoices.forceActiveFocus(); addSongsDialog.toggle(index, 0); }
                MouseArea {
                    anchors.fill: parent
                    onClicked: mouse => { songChoices.forceActiveFocus(); addSongsDialog.toggle(index, mouse.modifiers); }
                }
            }
            Label { anchors.centerIn: parent; text: library.trackCount ? Theme.t("music.empty.noMatchSongs") : Theme.t("music.empty.library"); visible: parent.count === 0; color: Theme.muted }
        }
        Label { text: addSongsDialog.feedback; visible: !!text; color: Theme.muted; Layout.fillWidth: true; wrapMode: Text.Wrap }
        RowLayout {
            Layout.fillWidth: true
            Label {
                Layout.fillWidth: true
                elide: Text.ElideRight
                readonly property int count: Object.keys(addSongsDialog.selectedIds).length
                text: Theme.t(count === 1 ? "common.songsSelected.one" : "common.songsSelected.other", {count: count})
                color: Theme.muted
            }
            FlatButton { text: Theme.t("common.cancel"); onClicked: addSongsDialog.reject() }
            FlatButton {
                objectName: "confirmAddSongs"; text: Theme.t("music.addSelected"); glyph: "list-plus"; primary: true; Layout.alignment: Qt.AlignRight
                enabled: Object.keys(addSongsDialog.selectedIds).length > 0
                onClicked: {
                    const ids = library.tracks.filter(t => !!addSongsDialog.selectedIds[t.id]).map(t => t.id);
                    const result = app.addTracksToCollection(addSongsDialog.shell ? addSongsDialog.shell.addSongsCollection : "", ids, "auto");
                    addSongsDialog.feedback = result.status === "error" ? result.message : Theme.t("music.addedSkipped", {added: result.added, skipped: result.skipped});
                    if (result.status === "done") addSongsDialog.selectedIds = ({});
                }
            }
        }
    }
}
