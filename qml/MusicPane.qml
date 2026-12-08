import QtQuick
import QtQuick.Controls
import QtQuick.Layouts
import SillyPlayer 1.0

Item {
    id: pane
    objectName: "musicPane"
    required property var shell
    property string tab: "Songs"
    property string albumView: "Generated"
    property string collectionId: ""
    property string collectionName: ""
    property string folderPath: ""
    property bool editMode: false
    property int songSortIndex: 0
    property bool songSortAsc: false
    property int collectionSortIndex: 0
    property bool collectionSortAsc: true
    property int artistSortIndex: 0
    property bool artistSortAsc: true
    property int playlistTabSortIndex: 0
    property bool playlistTabSortAsc: true
    property bool pendingSongsTop: false
    property bool pendingCollectionsTop: false
    property var selectedCollection: {
        let observed = collectionsRevision;
        return collectionId ? app.collections.find(c => c.id === collectionId) || ({}) : ({});
    }
    property bool editable: !!selectedCollection.id && !["generated", "artist"].includes(selectedCollection.kind)
    onCollectionIdChanged: { editMode = false; collectionSortIndex = 0; collectionSortAsc = true; clearSelection(); cancelReorder(); filter.text = ""; songs.contentY = 0; }
    onTabChanged: { clearSelection(); cancelReorder(); if (tab !== "Folders") folderPath = ""; }
    onSongSortIndexChanged: { pendingSongsTop = true; }
    onSongSortAscChanged: { pendingSongsTop = true; }
    onCollectionSortIndexChanged: { pendingSongsTop = true; }
    onCollectionSortAscChanged: { pendingSongsTop = true; }
    onArtistSortIndexChanged: { pendingCollectionsTop = true; }
    onArtistSortAscChanged: { pendingCollectionsTop = true; }
    onPlaylistTabSortIndexChanged: { pendingCollectionsTop = true; }
    onPlaylistTabSortAscChanged: { pendingCollectionsTop = true; }
    property bool selectionMode: false
    property var selectedKeys: ({})
    property string selectionAnchor: ""
    property var selectedRows: orderedTracks.filter(t => !!selectedKeys[rowKey(t)])
    property int selectedCount: selectedRows.length
    property string resultMessage: ""
    property bool bulkKeepAlive: false
    property bool bulkModalActive: !!(bulkActionsLoader.item && bulkActionsLoader.item.modalActive)
    property bool listKeyboard: {
        let item = shell.activeFocusItem;
        while (item) {
            if (item === songs || item === selectToggle || item === bulkToolbar) return true;
            item = item.parent;
        }
        return false;
    }
    function rowKey(track) { return track.memberId || track.id; }
    function clearSelection() { selectedKeys = ({}); selectionMode = false; selectionAnchor = ""; }
    readonly property bool allSelected: visibleTracks.length > 0 && visibleTracks.every(t => !!selectedKeys[rowKey(t)])
    function toggleAll() {
        if (allSelected) { let keys = Object.assign({}, selectedKeys); visibleTracks.forEach(t => delete keys[rowKey(t)]); selectedKeys = keys; selectionAnchor = ""; }
        else selectAll();
    }
    function selectAll() {
        selectionMode = true; cancelReorder();
        let keys = Object.assign({}, selectedKeys); visibleTracks.forEach(t => keys[rowKey(t)] = true); selectedKeys = keys;
        songs.forceActiveFocus();
    }
    function rowClick(track, modifiers) {
        songs.forceActiveFocus();
        const modified = !!(modifiers & (Qt.ControlModifier | Qt.ShiftModifier));
        if (!selectionMode && !modified) return false;
        selectionMode = true; cancelReorder();
        let keys = Object.assign({}, selectedKeys);
        const key = rowKey(track);
        const at = visibleTracks.findIndex(t => rowKey(t) === key);
        const anchor = visibleTracks.findIndex(t => rowKey(t) === selectionAnchor);
        if ((modifiers & Qt.ShiftModifier) && anchor >= 0) {
            if (!(modifiers & Qt.ControlModifier)) keys = ({});
            for (let i=Math.min(at,anchor); i<=Math.max(at,anchor); ++i) keys[rowKey(visibleTracks[i])] = true;
        } else {
            if (keys[key]) delete keys[key]; else keys[key] = true;
            selectionAnchor = key;
        }
        selectedKeys = keys;
        return true;
    }
    onVisibleTracksChanged: {
        if (Object.keys(selectedKeys).length > 0) {
            let keys = ({});
            orderedTracks.forEach(t => { if (selectedKeys[rowKey(t)]) keys[rowKey(t)] = true; });
            selectedKeys = keys;
        }
        cancelReorder();
    }
    property string dragMember: ""
    property int dragOrigin: -1
    property int dropSlot: -1
    property real dragY: 0
    function updateDrop(scenePoint) {
        if (!dragMember) return;
        dragY = songs.mapFromItem(null, scenePoint.x, scenePoint.y).y;
        dropSlot = Math.max(0, Math.min(songs.count, Math.round((songs.contentY + dragY) / 75)));
    }
    function cancelReorder() { dragMember = ""; dragOrigin = -1; dropSlot = -1; }
    function finishReorder() {
        if (!dragMember) return;
        const member = dragMember, from = dragOrigin, slot = dropSlot;
        cancelReorder();
        if (slot >= 0) app.moveMember(collectionId, member, slot > from ? slot - 1 : slot);
    }
    Timer {
        interval: 16; running: !!pane.dragMember; repeat: true
        onTriggered: {
            const movement = pane.dragY < 36 ? -9 : pane.dragY > songs.height - 36 ? 9 : 0;
            if (!movement) return;
            songs.contentY = Math.max(0, Math.min(Math.max(0, songs.contentHeight - songs.height), songs.contentY + movement));
            pane.dropSlot = Math.max(0, Math.min(songs.count, Math.round((songs.contentY + pane.dragY) / 75)));
        }
    }
    Loader {
        id: bulkActionsLoader
        // avoid shadowing BulkActions' required `pane` property against the root `id: pane`
        readonly property var ownerPane: pane
        active: pane.selectionMode || pane.bulkKeepAlive
        sourceComponent: BulkActions {
            pane: bulkActionsLoader.ownerPane
            shell: bulkActionsLoader.ownerPane.shell
            onModalActiveChanged: if (!modalActive && !bulkActionsLoader.ownerPane.selectionMode) bulkActionsLoader.ownerPane.bulkKeepAlive = false
        }
    }
    function bulkAction(action) {
        pane.bulkKeepAlive = true;
        if (bulkActionsLoader.item) bulkActionsLoader.item.run(action);
    }
    function focusSearch() {
        if (tab === "Folders" && !collectionId) {
            folderFilter.forceActiveFocus();
            folderFilter.selectAll();
        } else if (tab !== "Songs" && !collectionId) {
            collectionFilter.forceActiveFocus();
            collectionFilter.selectAll();
        } else {
            if (tab !== "Songs" && !collectionId) tab = "Songs";
            filter.forceActiveFocus();
            filter.selectAll();
        }
    }

    property int songsRevision: 0
    property int collectionsRevision: 0
    property int likedCount: library.likedCount
    property int recentCount: app.recentCount
    property string appliedQuery: ""
    property var tracksById: ({})
    readonly property var textCollator: (typeof Intl !== "undefined" && Intl.Collator) ? new Intl.Collator(undefined, { sensitivity: "base" }) : null
    function compareText(a, b) {
        return textCollator ? textCollator.compare(a || "", b || "") : (a || "").localeCompare(b || "");
    }
    onOrderedTracksChanged: {
        const lookup = {};
        for(const row of orderedTracks) {
            if(!lookup[row.id])lookup[row.id]=[];
            lookup[row.id].push(row);
        }
        tracksById=lookup;
    }
    Timer { id: searchDelay; interval: 120; onTriggered: pane.appliedQuery = filter.text.toLowerCase() }
    property var orderedTracks: {
        let observed = songsRevision;
        let dir = songSortAsc ? 1 : -1;
        let list = (collectionId ? app.collectionTracks(collectionId) : library.tracks).slice();
        if (!collectionId) {
            // SQLite already returns Songs ordered by added DESC, title COLLATE NOCASE
            if (songSortIndex === 1)
                list.sort((a, b) => dir * compareText(a.title, b.title));
            else if (songSortIndex === 2)
                list.sort((a, b) => (dir * compareText(a.artist, b.artist)) || compareText(a.title, b.title));
            else if (songSortIndex === 3)
                list.sort((a, b) => (dir * ((a.duration || 0) - (b.duration || 0))) || compareText(a.title, b.title));
            else if (songSortAsc)
                list.sort((a, b) => (dir * ((a.added || 0) - (b.added || 0))) || compareText(a.title, b.title));
        } else {
            let cdir = collectionSortAsc ? 1 : -1;
            if (collectionSortIndex === 1)
                list.sort((a, b) => (cdir * ((a.added || 0) - (b.added || 0))) || compareText(a.title, b.title));
            else if (collectionSortIndex === 2)
                list.sort((a, b) => cdir * compareText(a.title, b.title));
            else if (collectionSortIndex === 3)
                list.sort((a, b) => (cdir * compareText(a.artist, b.artist)) || compareText(a.title, b.title));
            else if (collectionSortIndex === 4)
                list.sort((a, b) => (cdir * ((a.duration || 0) - (b.duration || 0))) || compareText(a.title, b.title));
            else if (!collectionSortAsc)
                list.reverse();
        }
        // keep a plain JS snapshot so field patches remain available when a later search/sort rebuilds the view, without invalidating that view now
        return list.map(row => Object.assign({},row));
    }
    property var visibleTracks: !appliedQuery ? orderedTracks : orderedTracks.filter(t => ((t.title || "") + " " + (t.artist || "") + " " + (t.album || "")).toLowerCase().includes(appliedQuery))
    property var matchingCollections: !collectionFilter.text ? visibleCollections : visibleCollections.filter(c => c.name.toLowerCase().includes(collectionFilter.text.toLowerCase()))
    property var pinnedMatchingPlaylists: tab === "Playlists" && !collectionId ? matchingCollections.filter(c => !!c.pinned) : []
    property var listCollections: tab === "Playlists" && !collectionId ? matchingCollections.filter(c => !c.pinned) : matchingCollections
    property var visibleCollections: {
        let observed = collectionsRevision;
        if (tab === "Songs" || tab === "Folders") return [];
        let list = app.collections.filter(c => tab === "Playlists" ? c.kind === "playlist" : c.kind === (tab === "Artists" ? "artist" : albumView === "Generated" ? "generated" : "custom")).slice();
        if (tab === "Playlists") {
            let dir = playlistTabSortAsc ? 1 : -1;
            list.sort((a, b) => {
                if (!!a.pinned !== !!b.pinned) return a.pinned ? -1 : 1;
                if (playlistTabSortIndex === 1)
                    return dir * compareText(a.name, b.name);
                if (playlistTabSortIndex === 2)
                    return (dir * ((a.count || 0) - (b.count || 0))) || compareText(a.name, b.name);
                if (playlistTabSortIndex === 3)
                    return (dir * ((a.totalDuration || 0) - (b.totalDuration || 0))) || compareText(a.name, b.name);
                if (playlistTabSortIndex === 4)
                    return (dir * ((a.latestAdded || 0) - (b.latestAdded || 0))) || compareText(a.name, b.name);
                return dir * ((a.sortOrder || 0) - (b.sortOrder || 0));
            });
        } else if (tab === "Artists") {
            let dir = artistSortAsc ? 1 : -1;
            list.sort((a, b) => {
                if (!!a.pinned !== !!b.pinned) return a.pinned ? -1 : 1;
                if (artistSortIndex === 1)
                    return (dir * ((a.count || 0) - (b.count || 0))) || compareText(a.name, b.name);
                return dir * compareText(a.name, b.name);
            });
        }
        return list;
    }
    property var folderData: {
        let observed = collectionsRevision;
        if (tab !== "Folders" || collectionId) return ({ path: "", name: "Folders", parentPath: "", breadcrumbs: [], folders: [], tracks: [], allTracks: [] });
        return app.folderView(folderPath);
    }
    property var filteredSubfolders: {
        const q = folderFilter.text.trim().toLowerCase();
        const subs = folderData.folders || [];
        return q ? subs.filter(f => (f.name || "").toLowerCase().includes(q)) : subs;
    }
    property var filteredFolderTracks: {
        const q = folderFilter.text.trim().toLowerCase();
        const items = folderData.tracks || [];
        return q ? items.filter(t => ((t.title || "") + " " + (t.artist || "") + " " + (t.album || "")).toLowerCase().includes(q)) : items;
    }
    Connections {
        target: app
        function onCollectionsChanged() {
            pane.collectionsRevision++;
            // only rebuild song list when viewing a collection, not on the Songs tab
            if (pane.collectionId) pane.songsRevision++;
        }
        function onRecentChanged() { if(pane.collectionId === "recent") pane.songsRevision++; }
    }
    Connections {
        target: library
        function onChanged() {
            pane.collectionsRevision++;
            pane.songsRevision++;
        }
        function onTracksUpdated(patches) {
            for(const id in patches)for(const row of pane.tracksById[id] || [])Object.assign(row,patches[id]);
            songModel.patchTracks(patches);
            // membership changes affect Liked Songs only
            // ordinary song lists, artist/album groups and the saved playback queue keep their order
            if(pane.collectionId === "liked") {
                for(const id in patches)if(patches[id].liked !== undefined){pane.songsRevision++;break;}
            }
        }
    }
    ColumnLayout {
        anchors.fill: parent
        anchors.margins: pane.width > 700 ? 32 : 20
        spacing: 20
        visible: !shell.expanded
        RowLayout {
            Layout.fillWidth: true
            spacing: 6
            Flickable {
                Layout.fillWidth: true
                Layout.preferredHeight: 40
                contentWidth: musicNavigation.implicitWidth
                contentHeight: 40
                boundsBehavior: Flickable.StopAtBounds
                flickableDirection: Flickable.HorizontalFlick
                clip: true
                Row {
                    id: musicNavigation
                    spacing: 6
                    Repeater {
                        model: [
                            { id: "Songs", key: "music.tab.songs" },
                            { id: "Playlists", key: "music.tab.playlists" },
                            { id: "Artists", key: "music.tab.artists" },
                            { id: "Albums", key: "music.tab.albums" },
                            { id: "Folders", key: "music.tab.folders" }
                        ]
                        FlatButton {
                            required property var modelData
                            text: Theme.t(modelData.key)
                            objectName: "musicNav-" + modelData.id
                            navigation: true
                            leftPadding: pane.width < 440 ? 8 : 13
                            rightPadding: leftPadding
                            checked: pane.tab === modelData.id
                            onClicked: {
                                pane.tab = modelData.id;
                                pane.collectionId = "";
                                if (modelData.id === "Folders") pane.folderPath = "";
                                filter.text = "";
                            }
                        }
                    }
                }
            }
            FlatButton {
                glyph: "folder"
                hint: Theme.t("music.addFolder")
                onClicked: {
                    let path = app.chooseFolder();
                    if (path)
                        library.addFolder(path);
                }
            }
        }
        RowLayout {
            visible: pane.tab === "Albums" && !pane.collectionId
            spacing: 8
            FlatButton {
                text: Theme.t("music.albums.generated")
                checked: pane.albumView === "Generated"
                onClicked: pane.albumView = "Generated"
            }
            FlatButton {
                text: Theme.t("music.albums.custom")
                checked: pane.albumView === "Custom"
                onClicked: pane.albumView = "Custom"
            }
        }
        RowLayout {
            visible: !!pane.collectionId
            Layout.fillWidth: true
            spacing: 8
            FlatButton {
                glyph: "arrow-left"
                hint: Theme.t("common.back")
                onClicked: pane.collectionId = ""
            }
            Label {
                text: pane.selectedCollection.name || pane.collectionName
                color: Theme.text
                font.pixelSize: 18
                Layout.fillWidth: true
                elide: Text.ElideRight
            }
            FlatButton {
                glyph: "pin"
                hint: pane.selectedCollection.pinned ? Theme.t("music.unpin") : Theme.t("music.pinToTop")
                visible: pane.selectedCollection.kind === "playlist" || pane.selectedCollection.kind === "artist"
                checked: !!pane.selectedCollection.pinned
                onClicked: app.togglePin(pane.selectedCollection.kind, pane.selectedCollection.id)
            }
            FlatButton {
                glyph: "plus"; hint: Theme.t("music.addSongs"); visible: pane.editable
                onClicked: shell.addSongs(pane.collectionId)
            }
            FlatButton {
                glyph: pane.editMode ? "check" : "pencil"; hint: pane.editMode ? Theme.t("common.done") : Theme.t("music.reorderSongs")
                visible: pane.editable; checked: pane.editMode
                onClicked: pane.editMode = !pane.editMode
            }
            FlatButton {
                glyph: "download"; hint: Theme.t("music.exportPlaylist")
                visible: !!pane.collectionId && pane.orderedTracks.length > 0
                onClicked: {
                    const res = app.exportPlaylistM3u(pane.collectionId);
                    if (res && res.message) pane.resultMessage = res.message;
                }
            }
            FlatButton {
                glyph: "ellipsis"; hint: Theme.t("music.playlistOptions"); visible: pane.editable
                onClicked: shell.collectionMenu(pane.selectedCollection, this)
            }
        }
        RowLayout {
            visible: pane.tab === "Songs" || !!pane.collectionId
            Layout.fillWidth: true
            spacing: 8
            FlatButton {
                id: selectToggle
                objectName: "selectSongs"
                text: pane.selectionMode ? Theme.t("common.done") : Theme.t("music.select")
                glyph: pane.selectionMode ? "check" : "list-checks"
                outlined: true
                Layout.preferredHeight: 42
                Layout.alignment: Qt.AlignVCenter
                hint: pane.selectionMode ? Theme.t("music.exitSelection") : Theme.t("music.selectSongs")
                checked: pane.selectionMode
                onClicked: { if (pane.selectionMode) pane.clearSelection(); else { pane.selectionMode = true; pane.cancelReorder(); songs.forceActiveFocus(); } }
            }
            AppField {
                id: filter
                objectName: "musicTrackSearch"
                onTextChanged: { pane.selectionAnchor = ""; pane.cancelReorder(); songs.contentY = 0; if (!text) { searchDelay.stop(); pane.appliedQuery = ""; } else searchDelay.restart(); }
                search: true
                Layout.fillWidth: true
                Layout.preferredHeight: 42
                Layout.alignment: Qt.AlignVCenter
                placeholderText: pane.collectionId ? (pane.editable || pane.collectionId === "liked" || pane.collectionId === "recent" ? Theme.t("music.search.playlist") : Theme.t("music.search.collection")) : Theme.t("music.search.songs")
                selectByMouse: true
            }
            AppCombo {
                id: sort
                currentIndex: pane.songSortIndex
                onActivated: idx => {
                    pane.clearSelection();
                    pane.cancelReorder();
                    pane.songSortIndex = idx;
                    pane.songSortAsc = (idx === 1 || idx === 2);
                }
                model: [Theme.t("music.sort.recentlyAdded"), Theme.t("music.sort.title"), Theme.t("music.sort.artist"), Theme.t("music.sort.duration")]
                Layout.minimumWidth: 156
                Layout.preferredWidth: 168
                Layout.preferredHeight: 42
                Layout.alignment: Qt.AlignVCenter
                visible: !pane.collectionId
            }
            FlatButton {
                objectName: "songSortDirection"
                visible: !pane.collectionId
                outlined: true
                Layout.preferredWidth: 42
                Layout.preferredHeight: 42
                Layout.alignment: Qt.AlignVCenter
                glyph: pane.songSortAsc ? "arrow-up" : "arrow-down"
                hint: pane.songSortAsc ? Theme.t("common.ascending") : Theme.t("common.descending")
                onClicked: pane.songSortAsc = !pane.songSortAsc
            }
            AppCombo {
                id: collectionSort
                objectName: "collectionSort"
                currentIndex: pane.collectionSortIndex
                onActivated: idx => {
                    pane.clearSelection();
                    pane.cancelReorder();
                    pane.collectionSortIndex = idx;
                    pane.collectionSortAsc = (idx !== 1);
                }
                model: pane.editable
                    ? [Theme.t("music.sort.playlistOrder"), Theme.t("music.sort.recentlyAdded"), Theme.t("music.sort.title"), Theme.t("music.sort.artist"), Theme.t("music.sort.duration")]
                    : [Theme.t("music.sort.defaultOrder"), Theme.t("music.sort.recentlyAdded"), Theme.t("music.sort.title"), Theme.t("music.sort.artist"), Theme.t("music.sort.duration")]
                Layout.minimumWidth: 156
                Layout.preferredWidth: 168
                Layout.preferredHeight: 42
                Layout.alignment: Qt.AlignVCenter
                visible: !!pane.collectionId
            }
            FlatButton {
                objectName: "collectionSortDirection"
                visible: !!pane.collectionId
                outlined: true
                Layout.preferredWidth: 42
                Layout.preferredHeight: 42
                Layout.alignment: Qt.AlignVCenter
                glyph: pane.collectionSortAsc ? "arrow-up" : "arrow-down"
                hint: pane.collectionSortAsc ? Theme.t("common.ascending") : Theme.t("common.descending")
                onClicked: pane.collectionSortAsc = !pane.collectionSortAsc
            }
        }
        RowLayout {
            visible: pane.tab !== "Songs" && pane.tab !== "Folders" && !pane.collectionId
            Layout.fillWidth: true
            spacing: 8
            AppField {
                id: collectionFilter
                objectName: "playlistSearch"
                search: true
                placeholderText: pane.tab === "Playlists" ? Theme.t("music.search.playlists") : pane.tab === "Artists" ? Theme.t("music.search.artists") : Theme.t("music.search.albums")
                Layout.fillWidth: true
                Layout.preferredHeight: 42
                Layout.alignment: Qt.AlignVCenter
            }
            AppCombo {
                id: playlistTabSortCombo
                objectName: "playlistTabSort"
                visible: pane.tab === "Playlists"
                model: [Theme.t("music.sort.defaultOrder"), Theme.t("music.sort.name"), Theme.t("music.sort.songs"), Theme.t("music.sort.duration"), Theme.t("music.sort.recentlyUpdated")]
                currentIndex: pane.playlistTabSortIndex
                Layout.minimumWidth: 148
                Layout.preferredWidth: 162
                Layout.preferredHeight: 42
                Layout.alignment: Qt.AlignVCenter
                onActivated: idx => {
                    pane.playlistTabSortIndex = idx;
                    pane.playlistTabSortAsc = (idx === 0 || idx === 1);
                }
            }
            FlatButton {
                objectName: "playlistTabSortDirection"
                visible: pane.tab === "Playlists"
                outlined: true
                Layout.preferredWidth: 42
                Layout.preferredHeight: 42
                Layout.alignment: Qt.AlignVCenter
                glyph: pane.playlistTabSortAsc ? "arrow-up" : "arrow-down"
                hint: pane.playlistTabSortAsc ? Theme.t("common.ascending") : Theme.t("common.descending")
                onClicked: pane.playlistTabSortAsc = !pane.playlistTabSortAsc
            }
            AppCombo {
                id: artistSortCombo
                visible: pane.tab === "Artists"
                model: [Theme.t("music.sort.name"), Theme.t("music.sort.songs")]
                currentIndex: pane.artistSortIndex
                Layout.minimumWidth: 112
                Layout.preferredWidth: 122
                Layout.preferredHeight: 42
                Layout.alignment: Qt.AlignVCenter
                onActivated: idx => {
                    pane.artistSortIndex = idx;
                    pane.artistSortAsc = (idx === 0);
                }
            }
            FlatButton {
                objectName: "artistSortDirection"
                visible: pane.tab === "Artists"
                outlined: true
                Layout.preferredWidth: 42
                Layout.preferredHeight: 42
                Layout.alignment: Qt.AlignVCenter
                glyph: pane.artistSortAsc ? "arrow-up" : "arrow-down"
                hint: pane.artistSortAsc ? Theme.t("common.ascending") : Theme.t("common.descending")
                onClicked: pane.artistSortAsc = !pane.artistSortAsc
            }
        }
        ColumnLayout {
            visible: pane.tab === "Folders" && !pane.collectionId
            Layout.fillWidth: true
            Layout.fillHeight: true
            spacing: 12
            RowLayout {
                visible: !!pane.folderPath
                Layout.fillWidth: true
                spacing: 6
                FlatButton {
                    glyph: "arrow-left"
                    hint: Theme.t("music.folders.up")
                    onClicked: { pane.folderPath = pane.folderData.parentPath || ""; folderFilter.text = ""; }
                }
                Flickable {
                    Layout.fillWidth: true
                    Layout.preferredHeight: 36
                    contentWidth: breadcrumbRow.implicitWidth
                    contentHeight: 36
                    clip: true
                    boundsBehavior: Flickable.StopAtBounds
                    flickableDirection: Flickable.HorizontalFlick
                    Row {
                        id: breadcrumbRow
                        height: 36
                        spacing: 2
                        Repeater {
                            model: pane.folderData.breadcrumbs || []
                            Row {
                                required property var modelData
                                required property int index
                                height: 36
                                spacing: 2
                                AppIcon {
                                    visible: index > 0
                                    anchors.verticalCenter: parent.verticalCenter
                                    glyph: "chevron-right"
                                    width: 14; height: 14
                                    color: Theme.muted
                                }
                                FlatButton {
                                    anchors.verticalCenter: parent.verticalCenter
                                    text: modelData.name
                                    leftPadding: 8; rightPadding: 8
                                    checked: index === (pane.folderData.breadcrumbs || []).length - 1
                                    onClicked: { pane.folderPath = modelData.path; folderFilter.text = ""; }
                                }
                            }
                        }
                    }
                }
                FlatButton {
                    text: Theme.t("music.playAll")
                    glyph: "play"
                    outlined: true
                    visible: (pane.folderData.allTracks || []).length > 0
                    onClicked: {
                        const list = pane.folderData.allTracks || [];
                        if (list.length > 0)
                            app.playTrack(list[0].id, list, Theme.t("music.folders.source", {name: pane.folderData.name || Theme.t("music.tab.folders")}), "folder:" + pane.folderPath);
                    }
                }
            }
            AppField {
                id: folderFilter
                objectName: "folderSearch"
                search: true
                placeholderText: pane.folderPath ? Theme.t("music.search.filterFolder") : Theme.t("music.search.filterFolders")
                Layout.fillWidth: true
                Layout.preferredHeight: 42
            }
            ListView {
                id: folderList
                objectName: "folderTreeList"
                Layout.fillWidth: true
                Layout.fillHeight: true
                clip: true
                spacing: 3
                model: StableListModel {
                    id: folderTrackModel
                    rows: pane.tab === "Folders" && !pane.collectionId ? pane.filteredFolderTracks : []
                }
                ScrollBar.vertical: ScrollBar {}
                header: Column {
                    width: folderList.width
                    Repeater {
                        model: pane.tab === "Folders" && !pane.collectionId ? pane.filteredSubfolders : []
                        CollectionRow {
                            required property var modelData
                            width: parent.width
                            title: modelData.name
                            subtitle: (modelData.subfolderCount > 0
                                ? Theme.t(modelData.subfolderCount === 1 ? "common.folders.one" : "common.folders.other", {count: modelData.subfolderCount}) + " · "
                                : "") + Theme.t(modelData.trackCount === 1 ? "common.songs.one" : "common.songs.other", {count: modelData.trackCount})
                            glyph: "folder"
                            onClicked: { pane.folderPath = modelData.path; folderFilter.text = ""; folderList.contentY = 0; }
                        }
                    }
                }
                delegate: TrackRow {
                    required property var record
                    width: folderList.width
                    track: record
                    shell: pane.shell
                    sourceTracks: pane.filteredFolderTracks
                    sourceName: Theme.t("music.folders.source", {name: pane.folderData.name || Theme.t("music.tab.folders")})
                    sourceId: "folder:" + pane.folderPath
                }
                Label {
                    anchors.centerIn: parent
                    width: parent.width - 30
                    horizontalAlignment: Text.AlignHCenter
                    wrapMode: Text.WordWrap
                    visible: pane.filteredSubfolders.length === 0 && pane.filteredFolderTracks.length === 0
                    text: folderFilter.text ? Theme.t("music.folders.noMatch") : Theme.t("music.folders.empty")
                    color: Theme.muted
                    lineHeight: 1.5
                }
            }
        }
        FocusScope {
            id: bulkToolbar
            Layout.fillWidth: true
            implicitHeight: bulkFlow.implicitHeight
            visible: pane.selectionMode
            Flow {
                id: bulkFlow
                width: parent.width
                spacing: 4
                Label { text: Theme.t("common.selectedCount", {count: pane.selectedCount}); color: Theme.muted; height: 36; verticalAlignment: Text.AlignVCenter; rightPadding: 8 }
                FlatButton { objectName: "selectAllSongs"; text: pane.allSelected ? Theme.t("common.deselectAll") : Theme.t("common.selectAll"); enabled: pane.visibleTracks.length > 0; onClicked: pane.toggleAll() }
                FlatButton { objectName: "bulkAddPlaylist"; text: Theme.t("music.bulk.addToPlaylist"); glyph: "list-music"; enabled: pane.selectedCount > 0; onClicked: pane.bulkAction("playlist") }
                FlatButton { objectName: "bulkPlayNext"; text: Theme.t("music.bulk.playNext"); glyph: "skip-forward"; enabled: pane.selectedCount > 0; onClicked: pane.bulkAction("next") }
                FlatButton { objectName: "bulkAddQueue"; text: Theme.t("music.bulk.addToQueue"); glyph: "list-music"; enabled: pane.selectedCount > 0; onClicked: pane.bulkAction("queue") }
                FlatButton { objectName: "bulkEditTags"; text: Theme.t("music.bulk.editTags"); glyph: "pencil"; enabled: pane.selectedCount > 0 && !library.scanning && !library.trashing; onClicked: pane.bulkAction("editTags") }
                FlatButton { objectName: "bulkCleanTitles"; text: Theme.t("music.bulk.cleanTitles"); glyph: "check"; enabled: pane.selectedCount > 0 && !library.scanning && !library.trashing; onClicked: pane.bulkAction("cleanTitles") }
                FlatButton {
                    objectName: "bulkRemoveCollection"
                    text: pane.collectionId === "liked" ? Theme.t("player.likeRemove") : Theme.t("music.bulk.removeFromCollection")
                    glyph: "x"; visible: pane.editable || pane.collectionId === "liked"
                    enabled: pane.selectedCount > 0; onClicked: pane.bulkAction("remove")
                }
                FlatButton { text: Theme.t("music.bulk.removeFromLibrary"); enabled: pane.selectedCount > 0 && !library.scanning && !library.trashing; onClicked: pane.bulkAction("library") }
                FlatButton { objectName: "bulkTrash"; text: Theme.t("music.bulk.moveToTrash"); glyph: "trash-2"; enabled: pane.selectedCount > 0 && !library.trashing && !app.backup.busy; onClicked: pane.bulkAction("trash") }
            }
        }
        RowLayout {
            visible: !!pane.resultMessage
            Layout.fillWidth: true
            Label { text: pane.resultMessage; color: Theme.muted; wrapMode: Text.Wrap; Layout.fillWidth: true; font.pixelSize: 12 }
            FlatButton { glyph: "x"; hint: Theme.t("common.dismiss"); onClicked: pane.resultMessage = "" }
        }
        ListView {
            id: songs
            objectName: "musicSongList"
            reuseItems: false
            cacheBuffer: 160
            interactive: !pane.dragMember
            visible: pane.tab === "Songs" || !!pane.collectionId
            Layout.fillWidth: true
            Layout.fillHeight: true
            clip: true
            spacing: 3
            model: StableListModel {
                id: songModel
                rows: pane.visibleTracks
                // reset viewport after sorting so persistent index tracking doesnt jump to the bottom
                onRowsChanged: if (pane.pendingSongsTop) { pane.pendingSongsTop = false; Qt.callLater(() => songs.positionViewAtBeginning()); }
            }
            ScrollBar.vertical: ScrollBar {
            }
            Rectangle {
                objectName: "playlistDropMarker"
                parent: songs
                z: 20; visible: !!pane.dragMember && pane.dropSlot >= 0
                x: 0; y: Math.max(0, Math.min(songs.height - 2, pane.dropSlot * 75 - songs.contentY))
                width: songs.width; height: 2; color: Theme.accent
            }
            delegate: RowLayout {
                id: memberRow
                required property var record
                required property int index
                width: songs.width
                height: 72
                spacing: 0
                FlatButton {
                    id: memberGrip
                    objectName: "memberGrip-" + memberRow.index
                    glyph: "grip-vertical"
                    visible: pane.editMode && pane.editable
                    enabled: !filter.text && !pane.selectionMode && pane.collectionSortIndex === 0 && pane.collectionSortAsc
                    hint: filter.text ? Theme.t("music.reorder.clearSearch") : pane.selectionMode ? Theme.t("music.reorder.finishSelection") : (pane.collectionSortIndex !== 0 || !pane.collectionSortAsc) ? Theme.t("music.reorder.switchOrder") : Theme.t("common.dragToReorder")
                    checked: pane.dragMember === memberRow.record.memberId
                    MouseArea {
                        anchors.fill: parent
                        enabled: memberGrip.enabled
                        preventStealing: true
                        cursorShape: Qt.SizeVerCursor
                        property point startPoint
                        property bool began: false
                        onPressed: mouse => {
                            startPoint = mapToItem(null, mouse.x, mouse.y);
                            began = false;
                            songs.forceActiveFocus();
                        }
                        onPositionChanged: mouse => {
                            if (!pressed) return;
                            const point = mapToItem(null, mouse.x, mouse.y);
                            if (!began && Math.abs(point.y - startPoint.y) >= 8) {
                                began = true;
                                songs.currentIndex = memberRow.index;
                                pane.dragMember = memberRow.record.memberId;
                                pane.dragOrigin = memberRow.index;
                            }
                            if (began) pane.updateDrop(point);
                        }
                        onReleased: { pane.finishReorder(); began = false; }
                        onCanceled: { pane.cancelReorder(); began = false; }
                    }
                }
                TrackRow {
                    Layout.fillWidth: true
                    track: memberRow.record
                    selected: !!pane.selectedKeys[pane.rowKey(memberRow.record)]
                    selectionController: pane
                    shell: pane.shell
                    sourceTracks: pane.visibleTracks
                    sourceName: pane.collectionId ? (pane.selectedCollection.name || pane.collectionName) : "Songs"
                    sourceId: pane.collectionId
                }
                FlatButton {
                    objectName: "removeMember-" + memberRow.index
                    glyph: "x"; hint: Theme.t("music.removeEntry"); visible: pane.editMode && pane.editable && !pane.selectionMode
                    onClicked: app.removeMember(pane.collectionId, memberRow.record.memberId)
                }
            }
            Label {
                anchors.centerIn: parent
                width: parent.width - 30
                horizontalAlignment: Text.AlignHCenter
                wrapMode: Text.WordWrap
                visible: songs.count === 0
                text: filter.text ? Theme.t("music.empty.noMatchSongs") : library.scanning ? Theme.t("music.empty.scanning") : library.trackCount ? Theme.t("music.empty.noneHere") : Theme.t("music.empty.welcome")
                color: Theme.muted
                lineHeight: 1.5
            }
        }
        ListView {
            id: collections
            visible: pane.tab !== "Songs" && pane.tab !== "Folders" && !pane.collectionId
            Layout.fillWidth: true
            Layout.fillHeight: true
            cacheBuffer: 160
            clip: true
            model: StableListModel {
                id: collectionsModel
                rows: pane.tab !== "Songs" && pane.tab !== "Folders" && !pane.collectionId ? pane.listCollections : []
                onRowsChanged: if (pane.pendingCollectionsTop) { pane.pendingCollectionsTop = false; Qt.callLater(() => collections.positionViewAtBeginning()); }
            }
            ScrollBar.vertical: ScrollBar {
            }
            header: Column {
                width: collections.width
                Repeater {
                    model: pane.tab !== "Songs" && pane.tab !== "Folders" && !pane.collectionId ? pane.pinnedMatchingPlaylists : []
                    delegate: CollectionRow {
                        required property var modelData
                        width: collections.width
                        title: modelData.name
                        subtitle: (modelData.owner ? modelData.owner + " · " : "") + Theme.t(modelData.count === 1 ? "common.songs.one" : "common.songs.other", {count: modelData.count})
                        cover: modelData.cover || ""
                        pinned: true
                        actions: true
                        onClicked: { pane.collectionId = modelData.id; pane.collectionName = modelData.name; }
                        onMenuRequested: anchor => shell.collectionMenu(modelData, anchor)
                    }
                }
                CollectionRow {
                    width: parent.width
                    title: pane.tab === "Playlists" ? Theme.t("music.newPlaylist") : Theme.t("music.newAlbum")
                    glyph: "plus"
                    visible: pane.tab === "Playlists" || (pane.tab === "Albums" && pane.albumView === "Custom")
                    height: visible ? 68 : 0
                    onClicked: shell.newCollection(pane.tab === "Playlists" ? "playlist" : "custom")
                }
                CollectionRow {
                    objectName: "importPlaylistRow"
                    width: parent.width
                    title: Theme.t("music.importPlaylist")
                    subtitle: Theme.t("music.importPlaylist.desc")
                    glyph: "download"
                    visible: pane.tab === "Playlists" && !collectionFilter.text
                    height: visible ? 68 : 0
                    onClicked: {
                        const res = app.importPlaylistM3u();
                        if (res && res.message) pane.resultMessage = res.message;
                    }
                }
                CollectionRow {
                    width: parent.width
                    title: Theme.t("music.likedSongs"); subtitle: Theme.t(pane.likedCount === 1 ? "common.songs.one" : "common.songs.other", {count: pane.likedCount}); cover: library.likedCover; glyph: "heart"
                    visible: pane.tab === "Playlists" && Theme.t("music.likedSongs").toLowerCase().includes(collectionFilter.text.toLowerCase()); height: visible ? 68 : 0
                    onClicked: { pane.collectionId = "liked"; pane.collectionName = Theme.t("music.likedSongs"); }
                }
                CollectionRow {
                    objectName: "recentlyPlayedCollection"
                    width: parent.width
                    title: Theme.t("music.recentlyPlayed"); subtitle: Theme.t(pane.recentCount === 1 ? "common.songs.one" : "common.songs.other", {count: pane.recentCount}); cover: app.recentCover; glyph: "rotate-ccw"
                    visible: pane.tab === "Playlists" && Theme.t("music.recentlyPlayed").toLowerCase().includes(collectionFilter.text.toLowerCase()); height: visible ? 68 : 0
                    onClicked: { pane.collectionId = "recent"; pane.collectionName = Theme.t("music.recentlyPlayed"); }
                }
            }
            Label {
                anchors.horizontalCenter: parent.horizontalCenter
                y: collections.headerItem ? collections.headerItem.height + 24 : 24
                visible: !!collectionFilter.text && pane.matchingCollections.length === 0 && (pane.tab !== "Playlists" || (!Theme.t("music.likedSongs").toLowerCase().includes(collectionFilter.text.toLowerCase()) && !Theme.t("music.recentlyPlayed").toLowerCase().includes(collectionFilter.text.toLowerCase())))
                text: pane.tab === "Playlists" ? Theme.t("music.empty.noMatchPlaylists") : pane.tab === "Artists" ? Theme.t("music.empty.noMatchArtists") : Theme.t("music.empty.noMatchAlbums")
                color: Theme.muted
            }
            delegate: CollectionRow {
                required property var record
                width: collections.width
                title: record.name
                subtitle: (record.owner ? record.owner + " · " : "") + Theme.t(record.count === 1 ? "common.songs.one" : "common.songs.other", {count: record.count})
                cover: record.cover || ""
                pinned: !!record.pinned
                actions: record.kind !== "generated"
                onClicked: { pane.collectionId = record.id; pane.collectionName = record.name; }
                onMenuRequested: anchor => shell.collectionMenu(record, anchor)
            }
        }
    }
    Loader {
        anchors.fill: parent
        active: shell.expanded
        visible: shell.expanded
        sourceComponent: ColumnLayout {
        anchors.fill: parent
        anchors.margins: pane.height < 550 ? 16 : 24
        spacing: pane.height < 550 ? 4 : 8
        RowLayout {
            Layout.fillWidth: true
            FlatButton {
                glyph: "arrow-left"
                hint: Theme.t("common.back")
                onClicked: shell.collapse()
            }
            Item {
                Layout.fillWidth: true
            }
            FlatButton {
                glyph: "list-music"
                hint: Theme.t("player.queue")
                onClicked: shell.toggleQueue()
            }
            FlatButton {
                glyph: "ellipsis"
                hint: Theme.t("player.options")
                onClicked: shell.playerMenu(this)
            }
        }
        Item {
            Layout.fillHeight: true
            Layout.minimumHeight: 0
        }
        Item {
            Layout.alignment: Qt.AlignHCenter
            Layout.preferredWidth: Math.max(72, Math.min(pane.width - 100, pane.height - 390, 360))
            Layout.preferredHeight: Layout.preferredWidth
            Art { anchors.fill: parent; source: app.current.art || "" }
        }
        Item {
            implicitHeight: 10
        }
        Label {
            Layout.fillWidth: true
            text: app.current.title || Theme.t("player.chooseSong")
            horizontalAlignment: Text.AlignHCenter
            font.pixelSize: pane.width > 700 ? 24 : 19
            color: Theme.text
            elide: Text.ElideRight
        }
        Label {
            Layout.fillWidth: true
            text: app.current.artist || ""
            horizontalAlignment: Text.AlignHCenter
            color: Theme.muted
            font.pixelSize: 14
        }
        Label {
            objectName: "expandedSpeedBadge"
            Layout.alignment: Qt.AlignHCenter
            text: app.modifierLabel(app.current)
            visible: !!text
            color: Theme.accent; font.pixelSize: 11
        }
        ColumnLayout {
            Layout.alignment: Qt.AlignHCenter
            Layout.preferredWidth: Math.min(540, pane.width - 60)
            spacing: 0
            SeekBar {
                id: largeSeek
                Layout.fillWidth: true
                backend: music
            }
            RowLayout {
                Layout.fillWidth: true
                Label {
                    text: app.time(largeSeek.displayedSeconds)
                    color: Theme.muted
                    font.pixelSize: 11
                }
                Item {
                    Layout.fillWidth: true
                }
                Label {
                    text: music.duration > 0 ? app.time(music.duration) : Theme.t("common.unknownDuration")
                    color: Theme.muted
                    font.pixelSize: 11
                }
            }
        }
        RowLayout {
            Layout.alignment: Qt.AlignHCenter
            spacing: 18
            FlatButton {
                glyph: app.mode === 2 ? "shuffle" : app.mode === 1 ? "repeat-1" : "repeat"
                hint: [Theme.t("player.repeatQueue"), Theme.t("player.repeatOne"), Theme.t("player.shuffle")][app.mode]
                onClicked: app.cycleMode()
            }
            FlatButton {
                enabled: !!app.current.id
                glyph: "skip-back"
                hint: Theme.t("player.previous")
                onClicked: app.previous()
            }
            FlatButton {
                enabled: !!app.current.id
                glyph: (music.paused || music.pausing) ? "play" : "pause"
                hint: Theme.t("player.playPause")
                implicitWidth: 48
                implicitHeight: 48
                primary: true
                icon.width: 26
                icon.height: 26
                onClicked: app.toggle()
            }
            FlatButton {
                enabled: !!app.current.id
                glyph: "skip-forward"
                hint: Theme.t("player.next")
                onClicked: app.next()
            }
            FlatButton {
                glyph: "heart"
                hint: app.currentLiked ? Theme.t("player.likeRemove") : Theme.t("player.likeAdd")
                checked: app.currentLiked
                onClicked: app.like(app.current.id)
            }
        }
        RowLayout {
            Layout.alignment: Qt.AlignHCenter
            spacing: 8
            FlatButton {
                glyph: music.volume > 0 ? "volume-2" : "volume-x"
                hint: Theme.t("player.mute")
                onClicked: music.volume = music.volume > 0 ? 0 : 70
            }
            VolumeSlider {
                objectName: "expandedVolume"
                Layout.preferredWidth: Math.min(180, pane.width - 130)
                backend: music
                Accessible.name: Theme.t("player.volume")
            }
        }
        Label {
            Layout.alignment: Qt.AlignHCenter
            text: music.error
            visible: !!text
            color: Theme.danger
            wrapMode: Text.Wrap
            Layout.maximumWidth: pane.width - 50
        }
        Item {
            Layout.fillHeight: true
            Layout.minimumHeight: 0
        }
    }
    }
}
