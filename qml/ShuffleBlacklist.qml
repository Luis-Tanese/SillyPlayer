import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

AppDialog {
    id: dialog
    objectName: "shuffleBlacklist"
    parent: Overlay.overlay
    anchors.centerIn: parent
    width: Math.min((parent ? parent.width : 510) - 40, 470)
    padding: 16; topPadding: 4; bottomPadding: 12
    property bool artists: false
    property var entries: []
    property var selected: new Map()
    title: Theme.t(artists ? "settings.shuffle.artists" : "settings.shuffle.songs")
    function toggle(value) {
        const key = artists ? value.toLowerCase() : value;
        const updated = new Map(selected);
        if (updated.has(key)) updated.delete(key);
        else updated.set(key, value);
        selected = updated;
    }
    function edit(byArtist) {
        artists = byArtist;
        search.clear();
        const saved = (artists ? app.settings.excludedShuffleArtists : app.settings.excludedShuffleTracks) || [];
        const key = value => artists ? value.toLowerCase() : value;
        const chosen = new Map();
        const rows = new Map();
        for (const value of saved) chosen.set(key(value), value);
        const pool = artists ? app.collections : library.tracks;
        for (const entry of pool) {
            if (artists && entry.kind !== "artist") continue;
            const value = artists ? entry.name : entry.id;
            if (!value) continue;
            rows.set(key(value), { value, title: artists ? value : entry.title, artist: artists ? "" : entry.artist, cover: entry.cover || entry.art || "" });
        }
        const first = [];
        for (const [k, value] of chosen) {
            first.push(rows.get(k) || { value, title: value, artist: Theme.t("common.unavailable"), cover: "" });
            rows.delete(k);
        }
        selected = chosen;
        entries = first.concat(Array.from(rows.values()));
        open();
        search.forceActiveFocus();
    }
    onClosed: { entries = []; selected = new Map(); }
    onAccepted: app.setShuffleBlacklist(artists, Array.from(selected.values()))
    ColumnLayout {
        width: parent.width
        spacing: 8
        AppField {
            id: search
            Layout.fillWidth: true
            search: true
            placeholderText: Theme.t(dialog.artists ? "music.search.artists" : "music.search.library")
        }
        ListView {
            id: choices
            Layout.fillWidth: true
            Layout.preferredHeight: Theme.rowHeight * Math.max(1, Math.min(5, dialog.entries.length, Math.floor(((dialog.parent ? dialog.parent.height : 600) - 200) / Theme.rowHeight)))
            clip: true
            Component.onCompleted: Theme.tuneScroll(this)
            ScrollBar.vertical: ScrollBar {}
            model: {
                const query = search.text.trim().toLowerCase();
                return query ? dialog.entries.filter(e => ((e.title || "") + " " + (e.artist || "")).toLowerCase().includes(query)) : dialog.entries;
            }
            delegate: CollectionRow {
                required property var modelData
                readonly property string key: dialog.artists ? (modelData.value || "").toLowerCase() : (modelData.value || "")
                width: choices.width
                title: modelData.title
                subtitle: modelData.artist || ""
                cover: modelData.cover
                selectable: true
                selected: dialog.selected.has(key)
                onClicked: dialog.toggle(modelData.value)
            }
            Label { anchors.centerIn: parent; visible: !choices.count; text: Theme.t("settings.shuffle.empty"); color: Theme.muted }
        }
        RowLayout {
            Layout.fillWidth: true
            FlatButton { text: Theme.t("common.clearAll") + " (" + dialog.selected.size + ")"; enabled: dialog.selected.size > 0; onClicked: dialog.selected = new Map() }
            Item { Layout.fillWidth: true }
            FlatButton { text: Theme.t("common.cancel"); onClicked: dialog.reject() }
            FlatButton { text: Theme.t("common.save"); primary: true; onClicked: dialog.accept() }
        }
    }
}
