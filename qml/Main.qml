import QtQuick
import QtQuick.Controls
import QtQuick.Layouts
import QtQuick.Window
import SillyPlayer 1.0

ApplicationWindow {
    id: root
    width: 1160
    height: 800
    minimumWidth: 620
    minimumHeight: 540
    visible: true
    flags: Qt.Window | Qt.FramelessWindowHint | Qt.WindowMinimizeButtonHint | Qt.WindowMaximizeButtonHint | Qt.WindowSystemMenuHint
    title: "SillyPlayer"
    readonly property bool useQmlRoundedCorners: Qt.platform.os !== "windows"
    readonly property bool windowMaximizedState: visibility === Window.Maximized || visibility === Window.FullScreen
    readonly property int cornerRadius: useQmlRoundedCorners && !windowMaximizedState ? 8 : 0
    color: useQmlRoundedCorners ? "transparent" : Theme.bg
    background: Rectangle {
        color: Theme.bg
        radius: root.cornerRadius
    }
    function toggleMaximize() {
        if (visibility === Window.Maximized || visibility === Window.FullScreen)
            showNormal();
        else
            showMaximized();
    }
    function toggleFullscreen() {
        if (visibility === Window.FullScreen)
            showNormal();
        else
            showFullScreen();
    }
    property string page: "Music"
    property bool geometryReady: false
    Component.onCompleted: {
        // restore lastPage once so later settingsChanged signals cant snap the active page back
        if (["Music", "Browse", "Split", "Downloads", "Me!", "Settings"].includes(app.settings.lastPage))
            page = app.settings.lastPage;
        // restore window geometry once so later setting changes cannot snap a maximized window back
        width = Math.max(minimumWidth, Number(app.settings.windowWidth) || 1160);
        height = Math.max(minimumHeight, Number(app.settings.windowHeight) || 800);
        const sx = Number(app.settings.windowX);
        const sy = Number(app.settings.windowY);
        if (isFinite(sx) && isFinite(sy)) {
            const screens = Qt.application.screens;
            let onAnyScreen = false;
            for (let i = 0; i < screens.length; ++i) {
                const sc = screens[i];
                const left = sc.virtualX;
                const top = sc.virtualY;
                const right = left + sc.width;
                const bottom = top + sc.height;
                if (sx + width > left + 100 && sx < right - 100 &&
                    sy >= top - 40 && sy < bottom - 80) {
                    onAnyScreen = true;
                    break;
                }
            }
            if (onAnyScreen) {
                x = sx;
                y = sy;
            }
        }
        if (app.settings.windowMaximized)
            showMaximized();
        Qt.callLater(function() { geometryReady = true; });
    }
    Timer {
        id: windowStateSaver
        interval: 450
        onTriggered: {
            if (!root.geometryReady) return;
            const current = app.settings;
            const updates = {};
            if (root.visibility === Window.Windowed || root.visibility === Window.Maximized) {
                const maximized = root.visibility === Window.Maximized;
                if (Boolean(current.windowMaximized) !== maximized)
                    updates.windowMaximized = maximized;
            }
            if (root.visibility === Window.Windowed) {
                if (Number(current.windowWidth) !== root.width) updates.windowWidth = root.width;
                if (Number(current.windowHeight) !== root.height) updates.windowHeight = root.height;
                if (Number(current.windowX) !== root.x) updates.windowX = root.x;
                if (Number(current.windowY) !== root.y) updates.windowY = root.y;
            }
            if (current.lastPage !== root.page)
                updates.lastPage = root.page;
            if (Object.keys(updates).length > 0)
                app.setSettings(updates);
        }
    }
    onWidthChanged: {
        if (geometryReady && visibility === Window.Windowed) windowStateSaver.restart();
        if (page === "Split" && width < 960 && narrowPane.currentIndex === 0) {
            online.cancelResolution();
            youtubePlayer.pausePlayback();
        }
    }
    onHeightChanged: if (geometryReady && visibility === Window.Windowed) windowStateSaver.restart()
    onXChanged: if (geometryReady && visibility === Window.Windowed) windowStateSaver.restart()
    onYChanged: if (geometryReady && visibility === Window.Windowed) windowStateSaver.restart()
    onVisibilityChanged: function(visibility) { if (geometryReady && (visibility === Window.Windowed || visibility === Window.Maximized)) windowStateSaver.restart(); }
    property bool showLyrics: false
    Binding {
        target: app.lyrics
        property: "panelActive"
        value: root.visible && root.visibility !== Window.Minimized && root.expanded && musicPane.lyricsVisible
    }
    property bool expanded: false
    onExpandedChanged: {
        app.recordBreadcrumb("ui", "expanded=" + (expanded ? "1" : "0") + " page=" + page);
        if (!expanded) pageTrimTimer.restart();
    }
    property bool updateBannerDismissed: false
    property string returnPage: "Music"
    property bool videoOpen: false
    property var videoDetails: ({})
    property var selectedTrack: ({})
    property var selectedCollection: ({})
    property string collectionKind: "playlist"
    property bool renameMode: false
    property var downloadDetails: ({})
    property string addSongsCollection: ""
    property string duplicatePath: ""
    property bool editingText: activeFocusItem && (activeFocusItem.hasOwnProperty("selectedText") || activeFocusItem.hasOwnProperty("inputMethodComposing"))
    property bool videoKeyboard: !!(youtubePaneLoader.item && youtubePaneLoader.item.activeFocus) && videoOpen && (page === "Browse" || page === "Split")
    property bool videoVisible: videoOpen && !expanded && (page === "Browse" || (page === "Split" && (width >= 960 || narrowPane.currentIndex === 1)))
    property bool playerKeyboard: expanded || compactPlayer.activeFocus || videoKeyboard
    // track settingsPane and lazy dialog modals too so global shortcuts stay paused when dialogs are open
    property bool modalActive: musicPane.lyricsModal || !!(spotifyImportLoader.item && spotifyImportLoader.item.opened) || !!(libraryToolsLoader.item && libraryToolsLoader.item.opened) || !!(playlistDownloadLoader.item && playlistDownloadLoader.item.opened) || !!(sleepDialogLoader.item && sleepDialogLoader.item.opened) || musicPane.bulkModalActive || musicPane.menuOpen || !!(settingsPaneLoader.item && settingsPaneLoader.item.modalActive) || errorDialog.opened || nameDialog.opened || deleteDialog.opened || removeDuplicatesDialog.opened || !!(addDialogLoader.item && addDialogLoader.item.opened) || !!(metadataDialogsLoader.item && metadataDialogsLoader.item.modalActive) || !!(infoDialogLoader.item && infoDialogLoader.item.opened) || !!(speedDialogLoader.item && speedDialogLoader.item.opened) || !!(songVolumeLoader.item && songVolumeLoader.item.opened) || !!(eqDialogLoader.item && eqDialogLoader.item.opened) || !!(downloadDialogsLoader.item && downloadDialogsLoader.item.modalActive) || !!(addSongsLoader.item && addSongsLoader.item.opened) || detailsDialog.opened || trashDialog.opened || linkDialog.opened || songMenu.opened || expandedMenu.opened || collectionActions.opened
    Timer {
        id: pageTrimTimer
        interval: 250
        onTriggered: app.trimMemory(false)
    }
    // defer loader unload out of onClosed so Qt Quick finishes popup exit before destroying the item
    function scheduleUnload(loader) {
        Qt.callLater(function() {
            if (!loader) return;
            const item = loader.item;
            if (item && ((item.hasOwnProperty("opened") && item.opened) || (item.hasOwnProperty("modalActive") && item.modalActive)))
                return;
            loader.source = "";
            pageTrimTimer.restart();
        });
    }
    // defer page loader teardown a tick so button handlers and open popups finish unwinding before destruction
    function syncPageLoader(loader, wantActive, url, props) {
        if (wantActive) {
            if (!loader.item || loader.source.toString() !== url)
                loader.setSource(url, props || ({}));
        } else {
            Qt.callLater(function() {
                if (loader && !loader.wantActive) loader.source = "";
            });
        }
    }
    // load dialogs by url on demand so startup does not compile a pile of dialogs nobody opened yet
    function openLazy(loader, url, props) {
        if (!loader.item || loader.source.toString() !== url)
            loader.setSource(url, props || ({}));
        return loader.item;
    }
    function showTechnicalDetails(text) {
        technicalDetails.text = text;
        detailsDialog.open();
    }
    // map internal persisted job state enums to localized display labels
    function displayJobState(state) {
        const map = {
            "Active": "downloads.state.active",
            "Resolving": "downloads.state.resolving",
            "Post-processing": "downloads.state.postProcessing",
            "Queued": "downloads.state.queued",
            "Paused": "downloads.state.paused",
            "Interrupted": "downloads.state.interrupted",
            "Failed": "downloads.state.failed",
            "Completed": "downloads.state.completed",
            "Cancelled": "downloads.state.canceled"
        };
        return map[state] ? Theme.t(map[state]) : (state || "");
    }
    palette.window: Theme.bg
    palette.windowText: Theme.text
    palette.base: Theme.base
    palette.alternateBase: Theme.hover
    palette.text: Theme.text
    palette.button: Theme.hover
    palette.buttonText: Theme.text
    palette.highlight: Theme.accent
    palette.highlightedText: Theme.bg
    palette.placeholderText: Theme.muted
    palette.mid: Theme.hover
    palette.dark: Theme.base
    palette.midlight: Theme.rail
    palette.light: Theme.surface
    palette.shadow: Theme.base
    palette.brightText: Theme.text
    palette.toolTipBase: Theme.surface
    palette.toolTipText: Theme.text
    palette.link: Theme.accent
    palette.linkVisited: Theme.accent
    font.family: Theme.fontFamily
    font.pixelSize: Theme.fs(13)
    function navigate(target) {
        if (Theme.pinnedHelp && Theme.pinnedHelp.dismiss)
            Theme.pinnedHelp.dismiss();
        if (target !== "Browse" && target !== "Split")
            youtubePlayer.pausePlayback();
        if (expanded)
            expanded = false;
        if (page !== target) { musicPane.clearSelection(); musicPane.cancelReorder(); }
        page = target;
    }
    function expand(withLyrics) {
        if (!app.current.id)
            return;
        showLyrics = !!withLyrics;
        returnPage = page;
        page = "Music";
        expanded = true;
        youtubePlayer.pausePlayback();
    }
    function collapse() {
        expanded = false;
        page = returnPage;
    }
    function closeVideo() {
        online.cancelResolution();
        videoOpen = false;
        youtubePlayer.pausePlayback();
    }
    function toggleQueue() {
        queueDrawer.opened ? queueDrawer.close() : queueDrawer.open();
    }
    function trackMenu(track, anchor) {
        selectedTrack = track;
        songMenu.togglePopup(anchor, 0, anchor.height);
    }
    function playerMenu(anchor) {
        selectedTrack = app.current;
        expandedMenu.capturedSelection = true;
        expandedMenu.togglePopup(anchor, 0, anchor.height);
    }
    function collectionMenu(collection, anchor) {
        selectedCollection = collection;
        collectionActions.togglePopup(anchor, 0, anchor.height);
    }
    function newCollection(kind) {
        collectionKind = kind;
        renameMode = false;
        nameInput.text = "";
        nameDialog.open();
    }
    function openArtist(artist) {
        navigate("Music");
        musicPane.tab = "Artists";
        musicPane.collectionId = artist.id;
        musicPane.collectionName = artist.name;
    }
    function download(details) {
        downloadDetails = details;
        const item = openLazy(downloadDialogsLoader, "qrc:/qml/DownloadDialogs.qml", { shell: root, loader: downloadDialogsLoader });
        if (item) item.openDownload(details);
    }
    function startDownload(again) {
        if (downloadDialogsLoader.item) downloadDialogsLoader.item.startDownload(again);
    }
    function editSpeed(track) {
        const saved = library.track(track.id);
        if (!saved.id) return;
        selectedTrack = saved;
        const item = openLazy(speedDialogLoader, "qrc:/qml/SpeedDialog.qml", { shell: root, loader: speedDialogLoader });
        if (item) item.openForTrack(saved);
    }
    function editVolume(track) {
        const saved = library.track(track.id);
        if (!saved.id) return;
        selectedTrack = saved;
        const item = openLazy(songVolumeLoader, "qrc:/qml/SongVolumeDialog.qml");
        if (item) item.show(saved);
    }
    function editMetadata() {
        const item = openLazy(metadataDialogsLoader, "qrc:/qml/MetadataDialogs.qml", { shell: root, loader: metadataDialogsLoader });
        if (item) item.openForTrack(selectedTrack);
    }
    function showInfo() {
        const item = openLazy(infoDialogLoader, "qrc:/qml/SongInfoDialog.qml", { shell: root, loader: infoDialogLoader });
        if (item) item.open();
    }
    function openAddToPlaylist() {
        const item = openLazy(addDialogLoader, "qrc:/qml/AddToPlaylistDialog.qml", { shell: root, loader: addDialogLoader });
        if (item) item.open();
    }
    onClosing: function (close) {
        close.accepted = false;
        if (trayAvailable)
            hide();
        else
            showMinimized();
    }
    onPageChanged: {
        app.recordBreadcrumb("nav", "page=" + page + " expanded=" + (expanded ? "1" : "0"));
        if (geometryReady) {
            windowStateSaver.restart();
            pageTrimTimer.restart();
        }
        if ((page !== "Browse" && page !== "Split") || (page === "Split" && width < 960 && narrowPane.currentIndex === 0)) {
            online.cancelResolution();
            youtubePlayer.pausePlayback();
        }
    }
    Connections {
        target: app
        function onError(message) {
            errorLabel.text = message;
            errorDialog.open();
        }
    }
    Connections {
        target: music
        function onChanged() {
            if (music.error && !errorDialog.opened) {
                errorLabel.text = music.error;
            }
        }
    }
    Connections {
        target: online
        function onPlaybackRequested(refresh) {
            if (!refresh) {
                root.videoDetails = ({});
                root.videoOpen = true;
            }
        }
        function onDownloadReady(details) {
            root.download(details);
        }
        function onStreamReady(url, audio, headers) {
            root.videoDetails = online.details;
            if (!root.videoVisible)
                youtubePlayer.pausePlayback();
        }
    }

    function showSleepTimer() {
        const item = openLazy(sleepDialogLoader, "qrc:/qml/SleepDialog.qml");
        if (item) item.open();
    }
    function openEqualizer() {
        const item = openLazy(eqDialogLoader, "qrc:/qml/EqDialog.qml", { shell: root, loader: eqDialogLoader });
        if (item) item.open();
    }
    Loader {
        id: sleepDialogLoader
        Connections {
            target: sleepDialogLoader.item
            function onClosed() { root.scheduleUnload(sleepDialogLoader); }
        }
    }
    Connections {
        target: online.spotify
        function onOpened() {
            const item = root.openLazy(spotifyImportLoader, "qrc:/qml/SpotifyImportDialog.qml");
            if (item) item.openWithState();
        }
    }
    Loader {
        id: spotifyImportLoader
        Connections {
            target: spotifyImportLoader.item
            function onClosed() { root.scheduleUnload(spotifyImportLoader); }
        }
    }
    Connections {
        target: online.playlist
        function onOpened() {
            const item = root.openLazy(playlistDownloadLoader, "qrc:/qml/PlaylistDownloadDialog.qml");
            if (item) item.openWithState();
        }
    }
    Loader {
        id: playlistDownloadLoader
        Connections {
            target: playlistDownloadLoader.item
            function onClosed() { root.scheduleUnload(playlistDownloadLoader); }
        }
    }
    Connections {
        target: app.libraryTools
        function onOpened() {
            const item = root.openLazy(libraryToolsLoader, "qrc:/qml/LibraryToolsDialog.qml");
            if (item) item.open();
        }
    }
    Loader {
        id: libraryToolsLoader
        Connections {
            target: libraryToolsLoader.item
            function onClosed() { root.scheduleUnload(libraryToolsLoader); }
        }
    }

    Shortcut {
        sequence: "Ctrl+Alt+P"
        context: Qt.ApplicationShortcut
        enabled: !root.modalActive
        onActivated: app.setSetting("privateMode", !app.settings.privateMode)
    }
    Shortcut {
        sequence: "Space"
        enabled: !root.editingText && !root.modalActive && !queueDrawer.opened && !root.videoKeyboard
        onActivated: app.toggle()
    }
    Shortcut {
        sequence: "Space"
        enabled: !root.editingText && !root.modalActive && !queueDrawer.opened && root.videoKeyboard
        onActivated: youtubePlayer.toggle()
    }
    Shortcut {
        sequence: "Ctrl+Left"
        enabled: !root.editingText && !root.modalActive && !queueDrawer.opened
        onActivated: app.previous()
    }
    Shortcut {
        sequence: "Ctrl+Right"
        enabled: !root.editingText && !root.modalActive && !queueDrawer.opened
        onActivated: app.next()
    }
    function focusQuickSearch() {
        if (expanded) expanded = false;
        const browseOnly = page === "Browse" || (page === "Split" && root.width < 960 && narrowPane.currentIndex === 1);
        const browseFocused = page === "Split" && root.width >= 960 && youtubePaneLoader.item && youtubePaneLoader.item.activeFocus;
        if (browseOnly || browseFocused) {
            if (youtubePaneLoader.item) youtubePaneLoader.item.focusSearch();
        } else {
            if (page !== "Music" && page !== "Split") page = "Music";
            musicPane.focusSearch();
        }
    }
    Shortcut {
        sequence: "Ctrl+K"
        enabled: !root.modalActive && !queueDrawer.opened
        onActivated: root.focusQuickSearch()
    }
    Shortcut {
        sequence: "Ctrl+F"
        enabled: !root.modalActive && !queueDrawer.opened
        onActivated: root.focusQuickSearch()
    }
    Shortcut {
        sequence: "Ctrl+J"
        enabled: !root.modalActive
        onActivated: root.toggleQueue()
    }
    Shortcut {
        sequence: "M"
        enabled: !root.editingText && !root.modalActive && !queueDrawer.opened
        onActivated: {
            if (root.videoKeyboard)
                youtubePlayer.volume = youtubePlayer.volume > 0 ? 0 : 70;
            else
                compactPlayer.toggleMute();
        }
    }
    Shortcut {
        sequence: "Left"
        enabled: !root.editingText && !root.modalActive && !queueDrawer.opened && root.playerKeyboard
        onActivated: {
            let p = root.videoKeyboard ? youtubePlayer : music;
            p.seek(p.position - 5);
        }
    }
    Shortcut {
        sequence: "Right"
        enabled: !root.editingText && !root.modalActive && !queueDrawer.opened && root.playerKeyboard
        onActivated: {
            let p = root.videoKeyboard ? youtubePlayer : music;
            p.seek(p.position + 5);
        }
    }
    Shortcut {
        sequence: "Up"
        enabled: !root.editingText && !root.modalActive && !queueDrawer.opened && root.playerKeyboard
        onActivated: {
            let p = root.videoKeyboard ? youtubePlayer : music;
            const cap = (!root.videoKeyboard && root.expanded) ? 300 : Math.max(100, p.volume);
            p.volume = Math.min(cap, p.volume + 5);
        }
    }
    Shortcut {
        sequence: "Down"
        enabled: !root.editingText && !root.modalActive && !queueDrawer.opened && root.playerKeyboard
        onActivated: {
            let p = root.videoKeyboard ? youtubePlayer : music;
            p.volume = Math.max(0, p.volume - 5);
        }
    }
    Shortcut {
        sequence: "Ctrl+A"
        enabled: !root.editingText && !root.modalActive && !queueDrawer.opened && !root.expanded && (root.page === "Music" || root.page === "Split") && musicPane.listKeyboard
        onActivated: musicPane.selectAll()
    }
    Shortcut {
        sequence: "F11"
        context: Qt.ApplicationShortcut
        enabled: !root.modalActive
        onActivated: root.toggleFullscreen()
    }
    Shortcut {
        sequence: "Escape"
        enabled: !root.modalActive
        onActivated: {
            if (Theme.pinnedHelp && Theme.pinnedHelp.dismiss)
                Theme.pinnedHelp.dismiss();
            else if (compactPlayer.volumePopupOpen)
                compactPlayer.closeVolumePopup();
            else if (mePaneLoader.item && mePaneLoader.item.timeTooltipOpen)
                mePaneLoader.item.dismissTimeTooltip();
            else if (root.visibility === Window.FullScreen)
                root.showNormal();
            else if (queueDrawer.opened)
                queueDrawer.close();
            else if (root.expanded)
                root.collapse();
            else if (musicPane.dragMember)
                musicPane.cancelReorder();
            else if (musicPane.selectionMode)
                musicPane.clearSelection();
            else if (root.videoOpen) {
                root.closeVideo();
            }
        }
    }

    header: Item {
        height: Math.max(56, Theme.controlHeight + 20)
        // drag empty bar space to move window and double-click to toggle maximize across x11, wayland, and windows
        MouseArea {
            id: titleDragArea
            anchors.fill: parent
            property real pressX: 0
            property real pressY: 0
            property bool moveStarted: false
            onPressed: function(mouse) {
                pressX = mouse.x;
                pressY = mouse.y;
                moveStarted = false;
            }
            onPositionChanged: function(mouse) {
                if (!pressed || moveStarted) return;
                if (Math.abs(mouse.x - pressX) > 4 || Math.abs(mouse.y - pressY) > 4) {
                    moveStarted = true;
                    root.startSystemMove();
                }
            }
            onDoubleClicked: root.toggleMaximize()
        }
        Rectangle {
            anchors.bottom: parent.bottom
            height: 1
            width: parent.width
            color: Theme.separator
        }
        RowLayout {
            anchors.fill: parent
            anchors.leftMargin: Theme.pageMargin(root.width)
            anchors.rightMargin: 10
            spacing: 5
            Image {
                source: "qrc:/assets/brand/silly-cat.png"
                sourceSize: Qt.size(Math.round(88 * Screen.devicePixelRatio), Math.round(88 * Screen.devicePixelRatio))
                smooth: true
                mipmap: false
                Layout.preferredWidth: 36
                Layout.preferredHeight: 36
                fillMode: Image.PreserveAspectFit
            }
            Label {
                text: "SillyPlayer"
                color: Theme.text
                font.weight: Font.DemiBold
                font.pixelSize: Theme.fs(14)
                Layout.rightMargin: 20
                visible: root.width > 820
            }
            Repeater {
                model: [{ id: "Music", key: "nav.music" }, { id: "Browse", key: "nav.browse" }, { id: "Split", key: "nav.split" }, { id: "Downloads", key: "nav.downloads" }]
                FlatButton {
                    required property var modelData
                    text: Theme.t(modelData.key)
                    navigation: true
                    checked: root.page === modelData.id
                    onClicked: root.navigate(modelData.id)
                }
            }
            Item {
                Layout.fillWidth: true
            }
            FlatButton {
                objectName: "meNavigation"
                text: Theme.t("nav.me")
                navigation: true
                checked: root.page === "Me!"
                onClicked: root.navigate("Me!")
            }
            FlatButton {
                glyph: "settings"
                hint: Theme.t("nav.settings")
                checked: root.page === "Settings"
                onClicked: root.navigate("Settings")
            }
            Rectangle {
                Layout.preferredWidth: 1
                Layout.preferredHeight: 20
                Layout.leftMargin: 6
                Layout.rightMargin: 4
                color: Theme.separator
            }
            ToolButton {
                id: winMinBtn
                objectName: "windowMinimizeButton"
                implicitWidth: 36
                implicitHeight: 32
                padding: 0
                onClicked: root.showMinimized()
                ToolTip.visible: hovered
                ToolTip.text: Theme.t("window.minimize")
                Accessible.name: Theme.t("window.minimize")
                contentItem: Item {
                    Rectangle {
                        anchors.centerIn: parent
                        width: 11
                        height: 1.5
                        radius: 0.75
                        color: winMinBtn.hovered ? Theme.text : Theme.muted
                    }
                }
                background: Rectangle {
                    radius: Theme.controlRadius
                    color: winMinBtn.down ? Theme.hover : winMinBtn.hovered ? Qt.alpha(Theme.hover, 0.7) : "transparent"
                }
            }
            ToolButton {
                id: winMaxBtn
                objectName: "windowMaximizeButton"
                implicitWidth: 36
                implicitHeight: 32
                padding: 0
                onClicked: root.toggleMaximize()
                ToolTip.visible: hovered
                ToolTip.text: root.windowMaximizedState ? Theme.t("window.restore") : Theme.t("window.maximize")
                Accessible.name: root.windowMaximizedState ? Theme.t("window.restore") : Theme.t("window.maximize")
                contentItem: Item {
                    // single square when windowed, layered restore squares when maximized or fullscreen
                    Rectangle {
                        visible: !root.windowMaximizedState
                        anchors.centerIn: parent
                        width: 10
                        height: 10
                        radius: 1.5
                        color: "transparent"
                        border.width: 1.5
                        border.color: winMaxBtn.hovered ? Theme.text : Theme.muted
                    }
                    Item {
                        visible: root.windowMaximizedState
                        anchors.centerIn: parent
                        width: 11
                        height: 11
                        Rectangle {
                            x: 3
                            y: 0
                            width: 8
                            height: 8
                            radius: 1.2
                            color: "transparent"
                            border.width: 1.3
                            border.color: winMaxBtn.hovered ? Theme.text : Theme.muted
                        }
                        Rectangle {
                            x: 0
                            y: 3
                            width: 8
                            height: 8
                            radius: 1.2
                            color: winMaxBtn.hovered ? Theme.hover : Theme.bg
                            border.width: 1.3
                            border.color: winMaxBtn.hovered ? Theme.text : Theme.muted
                        }
                    }
                }
                background: Rectangle {
                    radius: Theme.controlRadius
                    color: winMaxBtn.down ? Theme.hover : winMaxBtn.hovered ? Qt.alpha(Theme.hover, 0.7) : "transparent"
                }
            }
            ToolButton {
                id: winCloseBtn
                objectName: "windowCloseButton"
                implicitWidth: 36
                implicitHeight: 32
                padding: 0
                onClicked: root.close()
                ToolTip.visible: hovered
                ToolTip.text: Theme.t("window.close")
                Accessible.name: Theme.t("window.close")
                contentItem: Item {
                    AppIcon {
                        anchors.centerIn: parent
                        glyph: "x"
                        width: 15
                        height: 15
                        color: winCloseBtn.hovered || winCloseBtn.down ? "#ffffff" : Theme.muted
                    }
                }
                background: Rectangle {
                    radius: Theme.controlRadius
                    color: winCloseBtn.down ? Qt.darker(Theme.danger, 1.15) : winCloseBtn.hovered ? Theme.danger : "transparent"
                }
            }
        }
    }
    // frameless resize edges and corners for linux x11, wayland, and windows fallback when windowed
    Item {
        parent: Overlay.overlay
        anchors.fill: parent
        z: 9999
        visible: root.visibility === Window.Windowed
        readonly property int edge: 6
        readonly property int corner: 10
        Rectangle {
            anchors.fill: parent
            color: "transparent"
            radius: root.cornerRadius
            border.width: 1
            border.color: Theme.separator
        }
        MouseArea {
            anchors { top: parent.top; left: parent.left; right: parent.right; leftMargin: parent.corner; rightMargin: parent.corner }
            height: parent.edge
            cursorShape: Qt.SizeVerCursor
            onPressed: root.startSystemResize(Qt.TopEdge)
        }
        MouseArea {
            anchors { bottom: parent.bottom; left: parent.left; right: parent.right; leftMargin: parent.corner; rightMargin: parent.corner }
            height: parent.edge
            cursorShape: Qt.SizeVerCursor
            onPressed: root.startSystemResize(Qt.BottomEdge)
        }
        MouseArea {
            anchors { left: parent.left; top: parent.top; bottom: parent.bottom; topMargin: parent.corner; bottomMargin: parent.corner }
            width: parent.edge
            cursorShape: Qt.SizeHorCursor
            onPressed: root.startSystemResize(Qt.LeftEdge)
        }
        MouseArea {
            anchors { right: parent.right; top: parent.top; bottom: parent.bottom; topMargin: parent.corner; bottomMargin: parent.corner }
            width: parent.edge
            cursorShape: Qt.SizeHorCursor
            onPressed: root.startSystemResize(Qt.RightEdge)
        }
        MouseArea {
            anchors { top: parent.top; left: parent.left }
            width: parent.corner; height: parent.corner
            cursorShape: Qt.SizeFDiagCursor
            onPressed: root.startSystemResize(Qt.TopEdge | Qt.LeftEdge)
        }
        MouseArea {
            anchors { top: parent.top; right: parent.right }
            width: parent.corner; height: parent.corner
            cursorShape: Qt.SizeBDiagCursor
            onPressed: root.startSystemResize(Qt.TopEdge | Qt.RightEdge)
        }
        MouseArea {
            anchors { bottom: parent.bottom; left: parent.left }
            width: parent.corner; height: parent.corner
            cursorShape: Qt.SizeBDiagCursor
            onPressed: root.startSystemResize(Qt.BottomEdge | Qt.LeftEdge)
        }
        MouseArea {
            anchors { bottom: parent.bottom; right: parent.right }
            width: parent.corner; height: parent.corner
            cursorShape: Qt.SizeFDiagCursor
            onPressed: root.startSystemResize(Qt.BottomEdge | Qt.RightEdge)
        }
    }
    ColumnLayout {
        anchors.fill: parent
        spacing: 0
        Rectangle {
            Layout.fillWidth: true
            visible: !!app.updateInfo.available && app.settings.updateNotifications !== false && !root.updateBannerDismissed
            implicitHeight: visible ? 40 : 0
            color: Qt.alpha(Theme.accent, 0.14)
            RowLayout {
                anchors.fill: parent
                anchors.leftMargin: 28
                anchors.rightMargin: 20
                spacing: 10
                Label {
                    text: Theme.t("update.available", {version: app.updateInfo.version || ""})
                    color: Theme.text
                    font.pixelSize: Theme.fs(12)
                    font.weight: Font.Medium
                    Layout.fillWidth: true
                }
                FlatButton {
                    text: Theme.t("update.viewRelease")
                    glyph: "external-link"
                    primary: true
                    onClicked: app.openReleasePage()
                }
                FlatButton {
                    glyph: "x"
                    hint: Theme.t("common.dismiss")
                    onClicked: root.updateBannerDismissed = true
                }
            }
            Rectangle { anchors.bottom: parent.bottom; width: parent.width; height: 1; color: Theme.separator }
        }
        Item {
            Layout.fillWidth: true
            Layout.fillHeight: true
            ColumnLayout {
                anchors.fill: parent
                spacing: 0
                visible: root.page === "Music" || root.page === "Browse" || root.page === "Split"
                property bool narrow: root.page === "Split" && root.width < 960
                RowLayout {
                    visible: parent.narrow
                    Layout.alignment: Qt.AlignHCenter
                    FlatButton {
                        text: Theme.t("nav.music")
                        checked: narrowPane.currentIndex === 0
                        onClicked: narrowPane.currentIndex = 0
                    }
                    FlatButton {
                        text: Theme.t("nav.browse")
                        checked: narrowPane.currentIndex === 1
                        onClicked: narrowPane.currentIndex = 1
                    }
                    Label {
                        text: Theme.t("split.widenHint")
                        color: Theme.muted
                        font.pixelSize: Theme.fs(11)
                    }
                }
                QtObject {
                    id: narrowPane
                    property int currentIndex: 0
                    onCurrentIndexChanged: if (currentIndex === 0 && root.width < 960 && root.page === "Split") {
                        online.cancelResolution();
                        youtubePlayer.pausePlayback();
                    }
                }
                SplitView {
                    Layout.fillWidth: true
                    Layout.fillHeight: true
                    orientation: Qt.Horizontal
                    handle: Rectangle {
                        objectName: "musicSplitHandle"
                        implicitWidth: 5
                        color: SplitHandle.hovered || SplitHandle.pressed ? Theme.accent : Theme.hover
                        opacity: 0.5
                    }
                    MusicPane {
                        id: musicPane
                        shell: root
                        SplitView.preferredWidth: root.width * 0.48
                        SplitView.minimumWidth: 340
                        visible: root.page === "Music" || (root.page === "Split" && (root.width >= 960 || narrowPane.currentIndex === 0))
                    }
                    Loader {
                        id: youtubePaneLoader
                        SplitView.fillWidth: true
                        SplitView.minimumWidth: 340
                        readonly property bool wantActive: root.page === "Browse" || root.page === "Split" || root.videoOpen
                        visible: root.page === "Browse" || (root.page === "Split" && (root.width >= 960 || narrowPane.currentIndex === 1))
                        onWantActiveChanged: root.syncPageLoader(youtubePaneLoader, wantActive, "qrc:/qml/YouTubePane.qml", { shell: root })
                        Component.onCompleted: if (wantActive) setSource("qrc:/qml/YouTubePane.qml", { shell: root })
                    }
                }
            }
            Loader {
                id: mePaneLoader
                anchors.fill: parent
                readonly property bool wantActive: root.page === "Me!"
                visible: wantActive
                onWantActiveChanged: root.syncPageLoader(mePaneLoader, wantActive, "qrc:/qml/MePane.qml", { objectName: "mePane", shell: root })
                Component.onCompleted: if (wantActive) setSource("qrc:/qml/MePane.qml", { objectName: "mePane", shell: root })
            }
            Loader {
                id: settingsPaneLoader
                anchors.fill: parent
                readonly property bool wantActive: root.page === "Settings"
                visible: wantActive
                onWantActiveChanged: root.syncPageLoader(settingsPaneLoader, wantActive, "qrc:/qml/SettingsPane.qml", { shell: root })
                Component.onCompleted: if (wantActive) setSource("qrc:/qml/SettingsPane.qml", { shell: root })
            }
            Loader {
                id: downloadsPaneLoader
                anchors.fill: parent
                anchors.margins: Theme.pageMargin(root.width)
                readonly property bool wantActive: root.page === "Downloads"
                visible: wantActive
                onWantActiveChanged: root.syncPageLoader(downloadsPaneLoader, wantActive, "qrc:/qml/DownloadsPane.qml", { shell: root })
                Component.onCompleted: if (wantActive) setSource("qrc:/qml/DownloadsPane.qml", { shell: root })
            }
        }
        PlayerBar {
            id: compactPlayer
            objectName: "compactPlayer"
            Layout.fillWidth: true
            visible: !root.expanded
            shell: root
        }
    }
    Drawer {
        id: queueDrawer
        padding: 0
        edge: Qt.RightEdge
        width: Math.min(root.width - 40, 410)
        height: root.height
        onClosed: pageTrimTimer.restart()
        background: Rectangle {
            color: Theme.base
            radius: root.cornerRadius
            Rectangle {
                visible: root.cornerRadius > 0
                anchors.left: parent.left
                anchors.top: parent.top
                anchors.bottom: parent.bottom
                width: Math.min(parent.width / 2, root.cornerRadius)
                color: Theme.base
            }
        }
        Loader {
            id: queueDrawerLoader
            anchors.fill: parent
            anchors.margins: Theme.pageMargin(queueDrawer.width)
            readonly property bool wantActive: queueDrawer.visible
            onWantActiveChanged: root.syncPageLoader(queueDrawerLoader, wantActive, "qrc:/qml/QueueDrawerContent.qml", { drawer: queueDrawer })
            Component.onCompleted: if (wantActive) setSource("qrc:/qml/QueueDrawerContent.qml", { drawer: queueDrawer })
        }
    }
    AppMenu {
        id: songMenu
        objectName: "songMenu"
        width: 300
        AppMenuItem {
            labelKey: "music.bulk.playNext"
            onTriggered: app.playNext(root.selectedTrack.id)
        }
        AppMenuItem {
            objectName: "songAddPlaylist"
            labelKey: "music.bulk.addToPlaylist"
            onTriggered: root.openAddToPlaylist()
        }
        AppMenuItem {
            labelKey: "player.speed"
            objectName: "songSpeedAction"
            onTriggered: root.editSpeed(root.selectedTrack)
        }
        AppMenuItem {
            objectName: "songVolumeAction"
            labelKey: "player.songVolume"
            onTriggered: root.editVolume(root.selectedTrack)
        }
        AppMenuItem {
            objectName: "songEqualizerAction"
            labelKey: "player.eq"
            onTriggered: root.openEqualizer()
        }
        AppMenuItem {
            labelKey: root.selectedTrack.liked ? "player.likeRemove" : "player.likeAdd"
            onTriggered: app.like(root.selectedTrack.id)
        }
        AppMenuItem {
            objectName: "excludeTrackShuffleAction"
            labelKey: { void app.settings; return app.isTrackExcludedFromShuffle(root.selectedTrack.id || "") ? "player.shuffle.includeSong" : "player.shuffle.excludeSong"; }
            onTriggered: app.toggleExcludeTrackFromShuffle(root.selectedTrack.id || "")
        }
        AppMenuItem {
            objectName: "excludeArtistShuffleAction"
            visible: !!(root.selectedTrack.artist || "").trim() && root.selectedTrack.artist.trim().toLowerCase() !== "unknown artist"; height: visible ? implicitHeight : 0
            labelKey: { void app.settings; return app.isArtistExcludedFromShuffle(root.selectedTrack.artist || "") ? "player.shuffle.includeArtist" : "player.shuffle.excludeArtist"; }
            onTriggered: app.toggleExcludeArtistFromShuffle(root.selectedTrack.artist || "")
        }
        AppMenuItem {
            labelKey: musicPane.selectedCollection.kind === "custom" ? "music.removeFromAlbum" : "music.removeFromPlaylist"
            visible: root.page !== "Me!" && !!musicPane.collectionId && musicPane.collectionId !== "liked" && musicPane.collectionId !== "recent" && !musicPane.collectionId.startsWith("album:") && !musicPane.collectionId.startsWith("artist:") && !musicPane.collectionId.startsWith("folder:")
            height: visible ? implicitHeight : 0
            onTriggered: app.removeMember(musicPane.collectionId, root.selectedTrack.memberId)
        }
        AppMenuItem {
            labelKey: "player.metadata.title"
            onTriggered: root.editMetadata()
        }
        AppMenuItem {
            labelKey: "player.songInfo"
            onTriggered: root.showInfo()
        }
        AppMenuItem {
            objectName: "songLinkAction"
            labelKey: "player.sourceLink"
            onTriggered: linkDialog.open()
        }
        AppMenuItem {
            labelKey: "music.bulk.moveToTrash"
            onTriggered: trashDialog.open()
        }
    }
    AppMenu {
        id: expandedMenu
        objectName: "expandedMenu"
        width: 256
        property bool capturedSelection: false
        onAboutToShow: if (!capturedSelection) { root.selectedTrack = app.current; capturedSelection = true; }
        onClosed: Qt.callLater(() => { if (!expandedMenu.opened) expandedMenu.capturedSelection = false; })
        function ensureTrack() {
            if (!capturedSelection) root.selectedTrack = app.current;
            return root.selectedTrack;
        }
        AppMenuItem { labelKey: "player.sleepTimer"; onTriggered: root.showSleepTimer() }
        AppMenuItem {
            labelKey: "player.speed"
            enabled: !!(root.selectedTrack && root.selectedTrack.id)
            onTriggered: root.editSpeed(expandedMenu.ensureTrack())
        }
        AppMenuItem {
            objectName: "expandedSongVolumeAction"
            labelKey: "player.songVolume"
            enabled: !!(root.selectedTrack && root.selectedTrack.id)
            onTriggered: root.editVolume(expandedMenu.ensureTrack())
        }
        AppMenuItem {
            labelKey: "player.eq"
            onTriggered: root.openEqualizer()
        }
        AppMenuItem {
            labelKey: "music.bulk.addToPlaylist"
            enabled: !!(root.selectedTrack && root.selectedTrack.id)
            onTriggered: { expandedMenu.ensureTrack(); root.openAddToPlaylist(); }
        }
        AppMenuItem {
            labelKey: "player.metadata.title"
            enabled: !!(root.selectedTrack && root.selectedTrack.id)
            onTriggered: { expandedMenu.ensureTrack(); root.editMetadata(); }
        }
        AppMenuItem {
            labelKey: "player.songInfo"
            enabled: !!(root.selectedTrack && root.selectedTrack.id)
            onTriggered: { expandedMenu.ensureTrack(); root.showInfo(); }
        }
        AppMenuItem {
            labelKey: "player.sourceLink"
            enabled: !!(root.selectedTrack && root.selectedTrack.id)
            onTriggered: { expandedMenu.ensureTrack(); linkDialog.open(); }
        }
        AppMenuItem {
            objectName: "expandedTrashAction"
            labelKey: "music.bulk.moveToTrash"
            enabled: !!(root.selectedTrack && root.selectedTrack.id)
            onTriggered: { expandedMenu.ensureTrack(); trashDialog.open(); }
        }
    }
    AppMenu {
        id: collectionActions
        width: 256
        AppMenuItem {
            labelKey: root.selectedCollection.kind === "artist"
                ? (root.selectedCollection.pinned ? "music.unpinArtist" : "music.pinArtist")
                : (root.selectedCollection.pinned ? "music.unpinPlaylist" : "music.pinPlaylist")
            visible: root.selectedCollection.kind === "playlist" || root.selectedCollection.kind === "artist"
            height: visible ? implicitHeight : 0
            onTriggered: app.togglePin(root.selectedCollection.kind, root.selectedCollection.id)
        }
        AppMenuItem {
            labelKey: root.selectedCollection.kind === "custom" ? "music.editAlbum" : "music.editPlaylist"
            visible: root.selectedCollection.kind !== "artist"
            height: visible ? implicitHeight : 0
            onTriggered: {
                root.renameMode = true;
                nameInput.text = root.selectedCollection.name;
                nameDialog.open();
            }
        }
        AppMenuItem {
            labelKey: "music.changeCover"
            visible: root.selectedCollection.kind !== "artist"
            height: visible ? implicitHeight : 0
            onTriggered: app.coverCollection(root.selectedCollection.id)
        }
        AppMenuItem {
            labelKey: root.selectedCollection.kind === "custom" ? "music.exportAlbum" : "music.exportPlaylist"
            visible: root.selectedCollection.kind !== "artist"
            height: visible ? implicitHeight : 0
            onTriggered: {
                const res = app.exportPlaylistM3u(root.selectedCollection.id);
                if (res && res.message) musicPane.resultMessage = res.message;
            }
        }
        AppMenuItem {
            objectName: "removePlaylistDuplicatesAction"
            labelKey: "music.removeDuplicates"
            visible: root.selectedCollection.kind === "playlist" || root.selectedCollection.kind === "custom"
            height: visible ? implicitHeight : 0
            onTriggered: {
                const count = app.countPlaylistDuplicates(root.selectedCollection.id);
                if (count <= 0) {
                    musicPane.resultMessage = Theme.t(root.selectedCollection.kind === "custom" ? "music.removeDuplicates.noneAlbum" : "music.removeDuplicates.nonePlaylist");
                    return;
                }
                removeDuplicatesDialog.duplicateCount = count;
                removeDuplicatesDialog.open();
            }
        }
        AppMenuItem {
            labelKey: root.selectedCollection.kind === "custom" ? "music.deleteAlbum" : "music.deletePlaylist"
            visible: root.selectedCollection.kind !== "artist"
            height: visible ? implicitHeight : 0
            onTriggered: deleteDialog.open()
        }
    }
    AppDialog {
        id: removeDuplicatesDialog
        objectName: "removeDuplicatesDialog"
        anchors.centerIn: parent
        width: Math.min(root.width - 40, 440)
        title: Theme.t("music.removeDuplicates.title")
        standardButtons: Dialog.Cancel
        property int duplicateCount: 0
        ColumnLayout {
            width: parent.width; spacing: 14
            Label {
                text: Theme.t(removeDuplicatesDialog.duplicateCount === 1 ? "music.removeDuplicates.confirm.one" : "music.removeDuplicates.confirm.other", {count: removeDuplicatesDialog.duplicateCount, name: root.selectedCollection.name || ""})
                color: Theme.text; Layout.fillWidth: true; wrapMode: Text.WordWrap
            }
            Label {
                text: Theme.t("music.removeDuplicates.keepOrder")
                color: Theme.muted; font.pixelSize: Theme.fs(12); Layout.fillWidth: true; wrapMode: Text.WordWrap
            }
            FlatButton {
                objectName: "confirmRemovePlaylistDuplicates"
                text: Theme.t("music.removeDuplicates"); glyph: "files"; primary: true; Layout.alignment: Qt.AlignRight
                onClicked: {
                    const res = app.removePlaylistDuplicates(root.selectedCollection.id);
                    removeDuplicatesDialog.close();
                    if (res.status === "done")
                        musicPane.resultMessage = Theme.t(res.removed === 1 ? "music.removeDuplicates.done.one" : "music.removeDuplicates.done.other", {count: res.removed});
                    else if (res.message) {
                        errorLabel.text = res.message; errorDialog.open();
                    }
                }
            }
        }
    }
    AppDialog {
        id: linkDialog
        objectName: "linkDialog"
        anchors.centerIn: parent
        width: Math.min(root.width - 40, 480)
        title: Theme.t("player.sourceLink")
        standardButtons: Dialog.Close
        property string url: ""
        property bool copied: false
        onAboutToShow: { url = app.sourceLink(root.selectedTrack.id || ""); copied = false; }
        ColumnLayout {
            width: parent.width; spacing: 14
            Label { text: root.selectedTrack.title || ""; color: Theme.text; Layout.fillWidth: true; elide: Text.ElideRight }
            AppField {
                objectName: "songLinkField"
                Layout.fillWidth: true
                text: linkDialog.url; readOnly: true; visible: !!linkDialog.url
                Accessible.name: Theme.t("player.sourceLink")
            }
            Label {
                text: Theme.t("player.sourceLink.none")
                color: Theme.muted; visible: !linkDialog.url
                Layout.fillWidth: true; wrapMode: Text.WordWrap
            }
            RowLayout {
                Layout.alignment: Qt.AlignRight
                FlatButton { objectName: "copySongLink"; text: linkDialog.copied ? Theme.t("common.copied") : Theme.t("common.copy"); enabled: !!linkDialog.url; onClicked: linkDialog.copied = app.copyLink(root.selectedTrack.id) }
                FlatButton { text: Theme.t("common.open"); glyph: "external-link"; enabled: !!linkDialog.url; onClicked: app.openLink(root.selectedTrack.id) }
            }
        }
    }
    AppDialog {
        id: trashDialog
        objectName: "trashSongDialog"
        anchors.centerIn: parent
        width: Math.min(root.width - 40, 450)
        title: Theme.t("music.bulk.trashSongTitle")
        standardButtons: Dialog.Cancel
        ColumnLayout {
            width: parent.width; spacing: 14
            Label { text: root.selectedTrack.title || ""; color: Theme.text; wrapMode: Text.WordWrap; Layout.fillWidth: true }
            Label { text: Theme.t("music.bulk.trashSongNote"); color: Theme.muted; wrapMode: Text.WordWrap; Layout.fillWidth: true }
            FlatButton {
                objectName: "confirmTrashSong"; text: Theme.t("music.bulk.moveToTrash"); glyph: "trash-2"
                Layout.alignment: Qt.AlignRight
                onClicked: {
                    const id = root.selectedTrack ? (root.selectedTrack.id || "") : "";
                    trashDialog.close();
                    if (!id) return;
                    // run after dialog close unwinds so tearing down the expanded player or opening an error dialog never collides in Qt 6 QML
                    Qt.callLater(function() {
                        app.trashTrack(id);
                        if (!app.current.id) root.expanded = false;
                    });
                }
            }
        }
    }
    AppDialog {
        id: errorDialog
        anchors.centerIn: parent
        width: Math.min(root.width - 60, 540)
        title: Theme.t("common.actionFailed")
        standardButtons: Dialog.Ok
        Label {
            id: errorLabel
            width: parent.width
            wrapMode: Text.WordWrap
            color: Theme.text
        }
    }
    AppDialog {
        id: nameDialog
        objectName: "collectionNameDialog"
        anchors.centerIn: parent
        width: 360
        title: root.renameMode ? Theme.t("music.renameCollection") : root.collectionKind === "custom" ? Theme.t("music.newAlbum") : Theme.t("music.newPlaylist")
        standardButtons: Dialog.Save | Dialog.Cancel
        AppField {
            id: nameInput
            width: parent.width
            placeholderText: Theme.t("common.name")
            selectByMouse: true
        }
        onAccepted: {
            if (root.renameMode) app.renameCollection(root.selectedCollection.id, nameInput.text);
            else app.createCollection(nameInput.text, root.collectionKind);
        }
        onOpened: {
            nameInput.forceActiveFocus();
            nameDialog.standardButton(Dialog.Save).enabled = Qt.binding(() => nameInput.text.trim().length > 0);
        }
    }
    AppDialog {
        id: deleteDialog
        anchors.centerIn: parent
        width: Math.min(root.width - 40, 420)
        title: Theme.t("music.deleteCollection.title")
        standardButtons: Dialog.Yes | Dialog.No
        ColumnLayout {
            width: parent.width
            Label {
                text: Theme.t("music.deleteCollection.desc")
                color: Theme.text
                Layout.fillWidth: true
                wrapMode: Text.WordWrap
            }
        }
        onAccepted: {
            // back out if the user deleted the playlist theyre currently looking at
            const deletedId = root.selectedCollection.id;
            app.deleteCollection(deletedId);
            if (musicPane.collectionId === deletedId) {
                musicPane.collectionId = "";
                musicPane.collectionName = "";
            }
        }
    }
    function insertTrack(collection, again = false) {
        const result = app.addTracksToCollection(collection, [root.selectedTrack.id], again ? "duplicates" : "auto");
        if (result.status === "done") {
            if (addDialogLoader.item) addDialogLoader.item.close();
            if (result.added > 0) musicPane.resultMessage = Theme.t("music.addedToPlaylist");
            else if (result.skipped > 0) musicPane.resultMessage = Theme.t("music.alreadyInPlaylist");
        } else if (result.message) {
            errorLabel.text = result.message; errorDialog.open();
        }
    }
    function addSongs(collection) {
        addSongsCollection = collection;
        const item = openLazy(addSongsLoader, "qrc:/qml/AddSongsDialog.qml", { shell: root, loader: addSongsLoader });
        if (item) item.openFresh();
    }
    AppDialog {
        id: detailsDialog
        anchors.centerIn: parent; width: Math.min(root.width - 40, 600)
        title: Theme.t("downloads.detailsTitle"); standardButtons: Dialog.Close
        ScrollView {
            width: parent.width; height: Math.min(300, root.height - 200); clip: true; contentWidth: availableWidth
            onContentItemChanged: Theme.tuneScroll(this)
            Component.onCompleted: Theme.tuneScroll(this)
            Label { id: technicalDetails; width: parent.width; wrapMode: Text.WrapAnywhere; color: Theme.text; font.pixelSize: Theme.fs(12) }
        }
    }
    Loader { id: addDialogLoader }
    Loader { id: addSongsLoader }
    Loader { id: metadataDialogsLoader }
    Loader { id: infoDialogLoader }
    Loader {
        id: songVolumeLoader
        Connections {
            target: songVolumeLoader.item
            function onClosed() { root.scheduleUnload(songVolumeLoader); }
        }
    }
    Loader { id: speedDialogLoader }
    Loader { id: eqDialogLoader }
    Loader { id: downloadDialogsLoader }
}
