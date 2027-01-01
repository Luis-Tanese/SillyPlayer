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
    onCollectionIdChanged: { editMode = false; collectionSortIndex = 0; collectionSortAsc = true; clearSelection(); cancelReorder(); filter.text = ""; Theme.resetScroll(songs); }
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
    readonly property bool menuOpen: selectionMenu.visible || addPlaylistMenu.visible
    property bool bulkModalActive: !!(bulkActionsLoader.item && bulkActionsLoader.item.modalActive)
    property bool listKeyboard: {
        let item = shell.activeFocusItem;
        while (item) {
            if (item === songs || item === selectToggle || item === bulkToolbar) return true;
            item = item.parent;
        }
        return false;
    }
    function rowKey(track) { return track ? (track.memberId || track.id || "") : ""; }
    function clearSelection() { selectedKeys = ({}); selectionMode = false; selectionAnchor = ""; }
    onSelectionModeChanged: if (!selectionMode) maybeReleaseBulkActions()
    function maybeReleaseBulkActions() {
        if (!pane.selectionMode && (!bulkActionsLoader.item || !bulkActionsLoader.item.keepAlive)) {
            // defer unload a tick so dialogs finish closing cleanly in Qt 6 without a dangling popup
            Qt.callLater(function() {
                if (!pane.selectionMode && (!bulkActionsLoader.item || !bulkActionsLoader.item.keepAlive))
                    pane.bulkKeepAlive = false;
            });
        }
    }
    readonly property bool allSelected: visibleTracks.length > 0 && visibleTracks.every(t => !!selectedKeys[rowKey(t)])
    function toggleAll() {
        if (allSelected) { let keys = Object.assign({}, selectedKeys); visibleTracks.forEach(t => delete keys[rowKey(t)]); selectedKeys = keys; selectionAnchor = ""; }
        else selectAll();
    }
    function selectAll() {
        if (!visibleTracks.length) return;
        selectionMode = true; cancelReorder();
        let keys = Object.assign({}, selectedKeys); visibleTracks.forEach(t => keys[rowKey(t)] = true); selectedKeys = keys;
        songs.forceActiveFocus();
    }
    function rowClick(track, modifiers) {
        songs.forceActiveFocus();
        const modified = !!(modifiers & (Qt.ControlModifier | Qt.ShiftModifier));
        if (!selectionMode && !modified) return false;
        const key = rowKey(track);
        const at = key ? visibleTracks.findIndex(t => rowKey(t) === key) : -1;
        if (at < 0) return true;
        selectionMode = true; cancelReorder();
        let keys = Object.assign({}, selectedKeys);
        const anchor = visibleTracks.findIndex(t => rowKey(t) === selectionAnchor);
        if ((modifiers & Qt.ShiftModifier) && anchor >= 0) {
            if (!(modifiers & Qt.ControlModifier)) keys = ({});
            for (let i = Math.min(at, anchor); i <= Math.max(at, anchor); ++i) {
                const row = visibleTracks[i];
                if (row) keys[rowKey(row)] = true;
            }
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
        dropSlot = Math.max(0, Math.min(songs.count, Math.round((songs.contentY + dragY) / Theme.rowHeight)));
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
            pane.dropSlot = Math.max(0, Math.min(songs.count, Math.round((songs.contentY + pane.dragY) / Theme.rowHeight)));
        }
    }
    Loader {
        id: bulkActionsLoader
        objectName: "bulkActionsLoader"
        readonly property bool wantActive: pane.selectionMode || pane.bulkKeepAlive
        onWantActiveChanged: {
            if (wantActive) setSource("qrc:/qml/BulkActions.qml", { musicPane: pane, shell: pane.shell });
            else source = "";
        }
        Connections {
            target: bulkActionsLoader.item
            function onKeepAliveChanged() {
                pane.maybeReleaseBulkActions();
            }
        }
    }
    function bulkAction(action) {
        pane.bulkKeepAlive = true;
        if (!bulkActionsLoader.item)
            bulkActionsLoader.setSource("qrc:/qml/BulkActions.qml", { musicPane: pane, shell: pane.shell });
        if (bulkActionsLoader.item) {
            bulkActionsLoader.item.run(action);
            if (!bulkActionsLoader.item.keepAlive)
                pane.bulkKeepAlive = false;
        } else {
            pane.bulkKeepAlive = false;
        }
    }
    function focusSearch() {
        if (emptyLibrary) return;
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

    readonly property bool emptyLibrary: tab === "Songs" && !collectionId && !library.trackCount && !library.scanning
    onEmptyLibraryChanged: if (emptyLibrary && selectionMode) clearSelection()
    function addFolder() {
        const path = app.chooseFolder();
        if (path) library.addFolder(path);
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
            folderTrackModel.patchTracks(patches);
            // membership changes affect Liked Songs only
            // ordinary song lists, artist/album groups and the saved playback queue keep their order
            if(pane.collectionId === "liked") {
                for(const id in patches)if(patches[id].liked !== undefined){pane.songsRevision++;break;}
            }
        }
    }
    component LibrarySort: AppCombo {
        id: picker
        required property bool ascending
        required property string directionName
        signal toggleDirection()
        readonly property bool compact: (pane.shell ? pane.shell.page === "Split" : false) && pane.width < 460
        implicitWidth: compact ? 112 : 202
        Layout.minimumWidth: implicitWidth
        rightPadding: 32 + Theme.controlHeight
        displayText: compact ? Theme.t("common.sort") : currentText
        Accessible.name: Theme.t("common.sort") + " · " + currentText
        ToolTip.visible: hovered && compact
        ToolTip.text: currentText
        indicator: AppIcon {
            glyph: "chevron-down"
            x: picker.width - Theme.controlHeight - 26
            y: (picker.height - height) / 2
            width: 15; height: 15
        }
        Rectangle {
            anchors.right: direction.left
            anchors.verticalCenter: parent.verticalCenter
            width: 1; height: 18; color: Theme.separator
        }
        FlatButton {
            id: direction
            anchors.right: parent.right
            anchors.verticalCenter: parent.verticalCenter
            anchors.rightMargin: 2
            width: Theme.controlHeight - 4
            height: width
            leftPadding: 0; rightPadding: 0
            icon.width: 16; icon.height: 16
            objectName: picker.directionName
            glyph: picker.ascending ? "arrow-up" : "arrow-down"
            hint: picker.ascending ? Theme.t("common.ascending") : Theme.t("common.descending")
            onClicked: picker.toggleDirection()
        }
    }
    ColumnLayout {
        anchors.fill: parent
        anchors.margins: Theme.pageMargin(pane.width)
        spacing: Theme.pageGap
        visible: !shell.expanded
        RowLayout {
            Layout.fillWidth: true
            spacing: 6
            Flickable {
                Layout.fillWidth: true
                Layout.preferredHeight: Theme.controlHeight
                contentWidth: musicNavigation.implicitWidth
                contentHeight: Theme.controlHeight
                boundsBehavior: Flickable.StopAtBounds
                boundsMovement: Flickable.StopAtBounds
                flickableDirection: Flickable.HorizontalFlick
                clip: true
                Row {
                    id: musicNavigation
                    spacing: 2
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
                            leftPadding: pane.width < 380 ? 4 : pane.width < 440 ? 6 : 12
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
                visible: !pane.emptyLibrary
                onClicked: pane.addFolder()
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
                font.pixelSize: Theme.fs(16)
                font.weight: Font.Medium
                Layout.fillWidth: true
                elide: Text.ElideRight
            }
            FlatButton {
                glyph: pane.selectedCollection.pinned ? "pin-off" : "pin"
                hint: pane.selectedCollection.pinned ? Theme.t("music.unpin") : Theme.t("music.pinToTop")
                visible: pane.selectedCollection.kind === "artist"
                checked: !!pane.selectedCollection.pinned
                onClicked: app.togglePin(pane.selectedCollection.kind, pane.selectedCollection.id)
            }
            FlatButton {
                glyph: "list-plus"; hint: Theme.t("music.addSongs"); visible: pane.editable
                onClicked: shell.addSongs(pane.collectionId)
            }
            FlatButton {
                glyph: pane.editMode ? "check" : "arrow-down-up"; hint: pane.editMode ? Theme.t("common.done") : Theme.t("music.reorderSongs")
                visible: pane.editable; checked: pane.editMode
                onClicked: pane.editMode = !pane.editMode
            }
            FlatButton {
                glyph: "file-output"; hint: Theme.t("music.exportPlaylist")
                visible: !pane.editable && !!pane.collectionId && pane.orderedTracks.length > 0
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
            visible: (pane.tab === "Songs" || !!pane.collectionId) && !pane.emptyLibrary
            Layout.fillWidth: true
            spacing: 8
            AppField {
                id: filter
                objectName: "musicTrackSearch"
                onTextChanged: { pane.selectionAnchor = ""; pane.cancelReorder(); Theme.resetScroll(songs); if (!text) { searchDelay.stop(); pane.appliedQuery = ""; } else searchDelay.restart(); }
                search: true
                Layout.fillWidth: true
                placeholderText: pane.collectionId ? (pane.editable || pane.collectionId === "liked" || pane.collectionId === "recent" ? Theme.t("music.search.playlist") : Theme.t("music.search.collection")) : Theme.t("music.search.songs")
                selectByMouse: true
            }
            FlatButton {
                id: selectToggle
                objectName: "selectSongs"
                text: pane.shell.page === "Split" && pane.width < 580 ? "" : pane.selectionMode ? Theme.t("common.done") : Theme.t("music.select")
                glyph: pane.selectionMode ? "check" : "list-checks"
                hint: pane.selectionMode ? Theme.t("music.exitSelection") : Theme.t("music.selectSongs")
                checked: pane.selectionMode
                onClicked: { if (pane.selectionMode) pane.clearSelection(); else { pane.selectionMode = true; pane.cancelReorder(); songs.forceActiveFocus(); } }
            }
            LibrarySort {
                id: sort
                objectName: "songSort"
                directionName: "songSortDirection"
                ascending: pane.songSortAsc
                onToggleDirection: pane.songSortAsc = !pane.songSortAsc
                currentIndex: pane.songSortIndex
                onActivated: idx => {
                    pane.clearSelection();
                    pane.cancelReorder();
                    pane.songSortIndex = idx;
                    pane.songSortAsc = (idx === 1 || idx === 2);
                }
                model: [Theme.t("music.sort.recentlyAdded"), Theme.t("music.sort.title"), Theme.t("music.sort.artist"), Theme.t("music.sort.duration")]
                visible: !pane.selectionMode && !pane.collectionId
            }
            LibrarySort {
                id: collectionSort
                directionName: "collectionSortDirection"
                ascending: pane.collectionSortAsc
                onToggleDirection: pane.collectionSortAsc = !pane.collectionSortAsc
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
                visible: !pane.selectionMode && !!pane.collectionId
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
            }
            FlatButton {
                objectName: "addCollection"
                visible: pane.tab === "Playlists" || (pane.tab === "Albums" && pane.albumView === "Custom")
                glyph: "plus"
                text: pane.shell.page === "Split" && pane.width < 580 ? "" : hint
                hint: pane.tab === "Playlists" ? Theme.t("common.add") : Theme.t("music.newAlbum")
                onClicked: {
                    if (pane.tab === "Playlists") addPlaylistMenu.togglePopup(this, Math.min(0, pane.width - x - addPlaylistMenu.width - Theme.pageMargin(pane.width)), height);
                    else shell.newCollection("custom");
                }
                AppMenu {
                    id: addPlaylistMenu
                    width: 300
                    AppMenuItem {
                        objectName: "newPlaylistAction"
                        labelKey: "music.newPlaylist"
                        onTriggered: shell.newCollection("playlist")
                    }
                    AppMenuItem {
                        objectName: "importPlaylistRow"
                        labelKey: "music.importPlaylist"
                        onTriggered: {
                            const res = app.importPlaylistM3u();
                            if (res && res.message) pane.resultMessage = res.message;
                        }
                    }
                }
            }
            LibrarySort {
                id: playlistTabSortCombo
                directionName: "playlistTabSortDirection"
                ascending: pane.playlistTabSortAsc
                onToggleDirection: pane.playlistTabSortAsc = !pane.playlistTabSortAsc
                objectName: "playlistTabSort"
                visible: pane.tab === "Playlists"
                model: [Theme.t("music.sort.defaultOrder"), Theme.t("music.sort.name"), Theme.t("music.sort.songs"), Theme.t("music.sort.duration"), Theme.t("music.sort.recentlyUpdated")]
                currentIndex: pane.playlistTabSortIndex
                onActivated: idx => {
                    pane.playlistTabSortIndex = idx;
                    pane.playlistTabSortAsc = (idx === 0 || idx === 1);
                }
            }
            LibrarySort {
                id: artistSortCombo
                directionName: "artistSortDirection"
                ascending: pane.artistSortAsc
                onToggleDirection: pane.artistSortAsc = !pane.artistSortAsc
                visible: pane.tab === "Artists"
                model: [Theme.t("music.sort.name"), Theme.t("music.sort.songs")]
                currentIndex: pane.artistSortIndex
                onActivated: idx => {
                    pane.artistSortIndex = idx;
                    pane.artistSortAsc = (idx === 0);
                }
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
                    Layout.preferredHeight: Theme.controlHeight
                    contentWidth: breadcrumbRow.implicitWidth
                    contentHeight: Theme.controlHeight
                    clip: true
                    boundsBehavior: Flickable.StopAtBounds
                    boundsMovement: Flickable.StopAtBounds
                    flickableDirection: Flickable.HorizontalFlick
                    Row {
                        id: breadcrumbRow
                        height: Theme.controlHeight
                        spacing: 2
                        Repeater {
                            model: pane.folderData.breadcrumbs || []
                            Row {
                                required property var modelData
                                required property int index
                                height: Theme.controlHeight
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
            }
            ListView {
                id: folderList
                objectName: "folderTreeList"
                Layout.fillWidth: true
                Layout.fillHeight: true
                clip: true
                spacing: 0
                Component.onCompleted: Theme.tuneScroll(this)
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
                            onClicked: { pane.folderPath = modelData.path; folderFilter.text = ""; Theme.resetScroll(folderList); }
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
            implicitHeight: Theme.controlHeight
            visible: pane.selectionMode
            RowLayout {
                anchors.fill: parent
                spacing: 4
                Label {
                    text: Theme.t("common.selectedCount", {count: pane.selectedCount})
                    color: Theme.muted
                    Layout.fillWidth: true
                    elide: Text.ElideRight
                    leftPadding: 8
                }
                FlatButton {
                    objectName: "selectAllSongs"
                    text: pane.allSelected ? Theme.t("common.deselectAll") : Theme.t("common.selectAll")
                    enabled: pane.visibleTracks.length > 0
                    onClicked: pane.toggleAll()
                }
                FlatButton {
                    objectName: "selectionActions"
                    text: Theme.t("common.actions")
                    glyph: "ellipsis"
                    enabled: pane.selectedCount > 0
                    onClicked: selectionMenu.togglePopup(this, width - selectionMenu.width, height)
                    AppMenu {
                        id: selectionMenu
                        width: 256
                        AppMenuItem { objectName: "bulkPlayNext"; labelKey: "music.bulk.playNext"; onTriggered: pane.bulkAction("next") }
                        AppMenuItem { objectName: "bulkAddQueue"; labelKey: "music.bulk.addToQueue"; onTriggered: pane.bulkAction("queue") }
                        AppMenuItem { objectName: "bulkAddPlaylist"; labelKey: "music.bulk.addToPlaylist"; onTriggered: pane.bulkAction("playlist") }
                        AppMenuItem { objectName: "bulkEditTags"; labelKey: "music.bulk.editTags"; enabled: !library.scanning && !library.trashing; onTriggered: pane.bulkAction("editTags") }
                        AppMenuItem { objectName: "bulkCleanTitles"; labelKey: "music.bulk.cleanTitles"; enabled: !library.scanning && !library.trashing; onTriggered: pane.bulkAction("cleanTitles") }
                        AppMenuItem {
                            objectName: "bulkRemoveCollection"
                            labelKey: pane.collectionId === "liked" ? "player.likeRemove"
                                : pane.selectedCollection.kind === "custom" ? "music.removeFromAlbum" : "music.removeFromPlaylist"
                            visible: pane.editable || pane.collectionId === "liked"
                            height: visible ? implicitHeight : 0
                            onTriggered: pane.bulkAction("remove")
                        }
                        AppMenuItem { labelKey: "music.bulk.removeFromLibrary"; enabled: !library.scanning && !library.trashing; onTriggered: pane.bulkAction("library") }
                        AppMenuItem { objectName: "bulkTrash"; labelKey: "music.bulk.moveToTrash"; enabled: !library.scanning && !library.trashing && !app.backup.busy; onTriggered: pane.bulkAction("trash") }
                    }
                }
            }
        }
        RowLayout {
            visible: !!pane.resultMessage
            Layout.fillWidth: true
            Label { text: pane.resultMessage; color: Theme.muted; wrapMode: Text.Wrap; Layout.fillWidth: true; font.pixelSize: Theme.fs(12) }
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
            spacing: 0
            Component.onCompleted: Theme.tuneScroll(this)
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
                x: 0; y: Math.max(0, Math.min(songs.height - 2, pane.dropSlot * Theme.rowHeight - songs.contentY))
                width: songs.width; height: 2; color: Theme.accent
            }
            delegate: RowLayout {
                id: memberRow
                required property var record
                required property int index
                width: songs.width
                height: Theme.rowHeight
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
                    glyph: "list-minus"; hint: Theme.t("music.removeEntry"); visible: pane.editMode && pane.editable && !pane.selectionMode
                    onClicked: app.removeMember(pane.collectionId, memberRow.record.memberId)
                }
            }
            ColumnLayout {
                anchors.centerIn: parent
                width: parent.width - 30
                visible: songs.count === 0
                spacing: Theme.pageGap
                Label {
                    Layout.fillWidth: true
                    horizontalAlignment: Text.AlignHCenter
                    wrapMode: Text.WordWrap
                    text: pane.emptyLibrary ? Theme.t("music.empty.library") : filter.text ? Theme.t("music.empty.noMatchSongs") : library.scanning ? Theme.t("music.empty.scanning") : Theme.t("music.empty.noneHere")
                    color: Theme.muted
                }
                FlatButton {
                    Layout.alignment: Qt.AlignHCenter
                    visible: pane.emptyLibrary
                    text: Theme.t("music.addFolder")
                    glyph: "folder"
                    primary: true
                    onClicked: pane.addFolder()
                }
            }
        }
        ListView {
            id: collections
            visible: pane.tab !== "Songs" && pane.tab !== "Folders" && !pane.collectionId
            Layout.fillWidth: true
            Layout.fillHeight: true
            cacheBuffer: 160
            clip: true
            Component.onCompleted: Theme.tuneScroll(this)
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
                        glyph: "list-music"
                        pinned: true
                        actions: true
                        onClicked: { pane.collectionId = modelData.id; pane.collectionName = modelData.name; }
                        onMenuRequested: anchor => shell.collectionMenu(modelData, anchor)
                    }
                }
                CollectionRow {
                    width: parent.width
                    title: Theme.t("music.likedSongs"); subtitle: Theme.t(pane.likedCount === 1 ? "common.songs.one" : "common.songs.other", {count: pane.likedCount}); cover: library.likedCover; glyph: "heart"
                    visible: pane.tab === "Playlists" && Theme.t("music.likedSongs").toLowerCase().includes(collectionFilter.text.toLowerCase()); height: visible ? implicitHeight : 0
                    onClicked: { pane.collectionId = "liked"; pane.collectionName = Theme.t("music.likedSongs"); }
                }
                CollectionRow {
                    objectName: "recentlyPlayedCollection"
                    width: parent.width
                    title: Theme.t("music.recentlyPlayed"); subtitle: Theme.t(pane.recentCount === 1 ? "common.songs.one" : "common.songs.other", {count: pane.recentCount}); cover: app.recentCover; glyph: "history"
                    visible: pane.tab === "Playlists" && Theme.t("music.recentlyPlayed").toLowerCase().includes(collectionFilter.text.toLowerCase()); height: visible ? implicitHeight : 0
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
                glyph: record.kind === "artist" ? "user-round" : record.kind === "playlist" ? "list-music" : ""
                pinned: !!record.pinned
                actions: record.kind !== "generated"
                onClicked: { pane.collectionId = record.id; pane.collectionName = record.name; }
                onMenuRequested: anchor => shell.collectionMenu(record, anchor)
            }
        }
    }
    readonly property bool lyricsVisible: !!expandedPlayerLoader.item && expandedPlayerLoader.item.lyricsVisible
    readonly property bool lyricsModal: !!expandedPlayerLoader.item && expandedPlayerLoader.item.lyricsModal
    Loader {
        id: expandedPlayerLoader
        objectName: "expandedPlayerLoader"
        anchors.fill: parent
        readonly property bool wantActive: shell.expanded
        visible: wantActive
        onWantActiveChanged: {
            if (wantActive) {
                if (!item || source.toString() !== "qrc:/qml/ExpandedPlayer.qml")
                    setSource("qrc:/qml/ExpandedPlayer.qml", { musicPane: pane, shell: pane.shell });
            } else {
                // defer unload a tick so button/dialog handlers and popups finish unwinding before destroying ExpandedPlayer
                Qt.callLater(function() {
                    if (!expandedPlayerLoader.wantActive) expandedPlayerLoader.source = "";
                });
            }
        }
        Component.onCompleted: if (wantActive) setSource("qrc:/qml/ExpandedPlayer.qml", { musicPane: pane, shell: pane.shell })
    }
}
