import QtQuick
import QtQuick.Controls
import QtQuick.Layouts
import QtQuick.Window

Item {
    id: pane
    objectName: "settingsPane"
    required property var shell
    property string category: "Appearance"
    property bool modalActive: false
    readonly property var categories: ["Appearance", "Playback", "Library and storage", "Phone sync", "Backup and restore", "Keyboard shortcuts", "About"]
    readonly property var categoryKeys: ["settings.category.appearance", "settings.category.playback", "settings.category.library", "settings.category.sync", "settings.category.backup", "settings.category.shortcuts", "settings.category.about"]
    readonly property var glyphs: ["settings", "music-2", "folder", "rotate-ccw", "download", "list-checks", "info"]
    readonly property bool wide: width >= 820
    RowLayout {
        anchors.fill: parent
        anchors.margins: pane.wide ? 24 : 16
        spacing: 24
        ScrollView {
            Layout.preferredWidth: pane.wide ? 228 : pane.width
            Layout.fillHeight: true
            visible: pane.wide || !pane.category
            contentWidth: availableWidth
            clip: true
            ColumnLayout {
                width: parent.width
                spacing: 4
                Label {
                    text: Theme.t("settings.title")
                    color: Theme.text
                    font.pixelSize: 22
                    font.weight: Font.DemiBold
                    Layout.leftMargin: 12
                    Layout.bottomMargin: 12
                }
                Repeater {
                    model: pane.categories
                    FlatButton {
                        required property string modelData
                        required property int index
                        objectName: "settingsCategory" + index
                        contentItem: RowLayout {
                            spacing: 10
                            AppIcon { glyph: pane.glyphs[index]; color: pane.category === modelData ? Theme.accent : Theme.muted; Layout.preferredWidth: 18; Layout.preferredHeight: 18 }
                            Label { text: Theme.t(pane.categoryKeys[index]); color: pane.category === modelData ? Theme.accent : Theme.text; font.pixelSize: 13; font.weight: pane.category === modelData ? Font.Medium : Font.Normal; Layout.fillWidth: true; elide: Text.ElideRight }
                        }
                        text: Theme.t(pane.categoryKeys[index])
                        glyph: pane.glyphs[index]
                        checked: pane.category === modelData
                        Layout.fillWidth: true
                        implicitHeight: 40
                        leftPadding: 12
                        rightPadding: 12
                        onClicked: { pane.category = modelData; settingsScroll.contentItem.contentY = 0; }
                    }
                }
            }
        }
        Rectangle {
            visible: pane.wide
            Layout.preferredWidth: 1
            Layout.fillHeight: true
            color: Theme.separator
        }
        ColumnLayout {
            Layout.fillWidth: true
            Layout.fillHeight: true
            visible: !!pane.category
            spacing: 12
            FlatButton {
                text: Theme.t("settings.title")
                glyph: "arrow-left"
                outlined: true
                visible: !pane.wide
                onClicked: pane.category = ""
            }
            ScrollView {
                id: settingsScroll
                objectName: "settingsScroll"
                Layout.fillWidth: true
                Layout.fillHeight: true
                contentWidth: availableWidth
                clip: true
                Item {
                    width: settingsScroll.availableWidth
                    implicitHeight: sectionLoader.implicitHeight + 24
                    Loader {
                        id: sectionLoader
                        width: Math.min(parent.width - 8, 720)
                        sourceComponent: [category0, category2, category3, category4, category5, category6, category7][pane.categories.indexOf(pane.category)] || null
                    }
                }
            }
        }
    }
    Component {
        id: category0
        ColumnLayout {
            spacing: 16
            Label {
                text: Theme.t("settings.category.appearance")
                color: Theme.text
                font.pixelSize: 20
                font.weight: Font.DemiBold
            }
            Rectangle {
                Layout.fillWidth: true
                implicitHeight: appearanceCard.implicitHeight + 36
                radius: 10
                color: Theme.surface
                border.width: 1
                border.color: Theme.separator
                ColumnLayout {
                    id: appearanceCard
                    anchors.fill: parent
                    anchors.margins: 18
                    spacing: 14
                    Label {
                        text: Theme.t("settings.appearance.theme")
                        color: Theme.text
                        font.pixelSize: 15
                        font.weight: Font.Medium
                    }
                    RowLayout {
                        Layout.fillWidth: true
                        spacing: 12
                        Label {
                            text: Theme.t("settings.appearance.palette")
                            color: Theme.muted
                            Layout.preferredWidth: 120
                        }
                        AppCombo {
                            model: Object.keys(Theme.palettes)
                            currentIndex: model.indexOf(Theme.canonicalPalette(app.settings.palette))
                            Layout.preferredWidth: 180
                            onActivated: app.setSetting("palette", currentText)
                        }
                    }
                    RowLayout {
                        Layout.fillWidth: true
                        spacing: 12
                        Label {
                            text: Theme.t("settings.appearance.mode")
                            color: Theme.muted
                            Layout.preferredWidth: 120
                        }
                        AppCombo {
                            model: [Theme.t("settings.appearance.mode.dark"), Theme.t("settings.appearance.mode.light")]
                            currentIndex: app.settings.light ? 1 : 0
                            Layout.preferredWidth: 180
                            onActivated: app.setSetting("light", currentIndex === 1)
                        }
                    }
                    Rectangle { Layout.fillWidth: true; height: 1; color: Theme.separator }
                    AppCheck {
                        objectName: "cropArtworkToggle"
                        text: Theme.t("settings.appearance.cropArtwork")
                        checked: app.settings.cropArtwork !== undefined ? !!app.settings.cropArtwork : true
                        onToggled: app.setSetting("cropArtwork", checked)
                    }
                    Label {
                        text: Theme.t("settings.appearance.cropArtwork.desc")
                        color: Theme.muted
                        font.pixelSize: 12
                        wrapMode: Text.Wrap
                        Layout.fillWidth: true
                    }
                }
            }
            Rectangle {
                Layout.fillWidth: true
                implicitHeight: languageCard.implicitHeight + 36
                radius: 10
                color: Theme.surface
                border.width: 1
                border.color: Theme.separator
                ColumnLayout {
                    id: languageCard
                    anchors.fill: parent
                    anchors.margins: 18
                    spacing: 12
                    Label {
                        text: Theme.t("settings.appearance.language")
                        color: Theme.text
                        font.pixelSize: 15
                        font.weight: Font.Medium
                    }
                    RowLayout {
                        Layout.fillWidth: true
                        spacing: 12
                        Label {
                            text: Theme.t("settings.appearance.language.label")
                            color: Theme.muted
                            Layout.preferredWidth: 120
                        }
                        AppCombo {
                            id: languageCombo
                            objectName: "languageSelector"
                            model: {
                                void i18n.revision;
                                return i18n.languages.map(function(entry) {
                                    if (entry.code === "system") return Theme.t("settings.appearance.language.system");
                                    return entry.nativeName === entry.name ? entry.name : (entry.nativeName + " (" + entry.name + ")");
                                });
                            }
                            currentIndex: {
                                void i18n.revision;
                                const target = app.settings.language || "system";
                                const idx = i18n.languages.findIndex(function(entry) { return entry.code === target; });
                                return idx >= 0 ? idx : 0;
                            }
                            Layout.preferredWidth: 220
                            onActivated: function(index) {
                                const entry = i18n.languages[index];
                                if (entry && entry.code) app.setSetting("language", entry.code);
                            }
                        }
                        FlatButton {
                            glyph: "rotate-ccw"
                            hint: Theme.t("settings.appearance.language.reload")
                            outlined: true
                            onClicked: i18n.reload()
                        }
                    }
                    Label {
                        text: Theme.t("settings.appearance.language.desc")
                        color: Theme.muted
                        font.pixelSize: 12
                        wrapMode: Text.WordWrap
                        Layout.fillWidth: true
                    }
                    Label {
                        text: Theme.t("settings.appearance.language.customHint")
                        color: Theme.muted
                        font.pixelSize: 11
                        wrapMode: Text.WordWrap
                        Layout.fillWidth: true
                    }
                }
            }
        }
    }
    Component {
        id: category2
        ColumnLayout {
            spacing: 16
            Label {
                text: Theme.t("settings.category.playback")
                color: Theme.text
                font.pixelSize: 20
                font.weight: Font.DemiBold
            }
            Rectangle {
                Layout.fillWidth: true
                implicitHeight: audioCard.implicitHeight + 36
                radius: 10
                color: Theme.surface
                border.width: 1
                border.color: Theme.separator
                ColumnLayout {
                    id: audioCard
                    anchors.fill: parent
                    anchors.margins: 18
                    spacing: 14
                    Label {
                        text: Theme.t("settings.playback.audioTransitions")
                        color: Theme.text
                        font.pixelSize: 15
                        font.weight: Font.Medium
                    }
                    Flow {
                        Layout.fillWidth: true
                        spacing: 10
                        FlatButton {
                            text: Theme.t("player.eq")
                            glyph: "settings"
                            outlined: true
                            checked: !!app.settings.eqEnabled
                            onClicked: pane.shell.openEqualizer()
                        }
                        FlatButton {
                            text: app.sleepTimer.active ? Theme.t("player.sleepTimer.active", {time: app.time(app.sleepTimer.remainingSeconds)}) : Theme.t("player.sleepTimer")
                            glyph: "clock"
                            outlined: true
                            checked: app.sleepTimer.active
                            onClicked: pane.shell.showSleepTimer()
                        }
                    }
                    Rectangle { Layout.fillWidth: true; implicitHeight: 1; color: Theme.separator }
                    AppCheck {
                        objectName: "smartShuffleEnabled"
                        text: Theme.t("settings.playback.smartShuffle")
                        checked: !!app.settings.smartShuffle
                        onToggled: app.setSetting("smartShuffle", checked)
                    }
                    Label {
                        text: Theme.t("settings.playback.smartShuffle.desc")
                        color: Theme.muted
                        font.pixelSize: 12
                        Layout.fillWidth: true
                        wrapMode: Text.WordWrap
                    }
                    Rectangle { Layout.fillWidth: true; implicitHeight: 1; color: Theme.separator }
                    AppCheck {
                        objectName: "pauseFadeEnabled"
                        text: Theme.t("settings.playback.pauseFade")
                        checked: app.settings.pauseFadeEnabled
                        onToggled: app.setSetting("pauseFadeEnabled", checked)
                    }
                    RowLayout {
                        Layout.fillWidth: true
                        spacing: 12
                        enabled: app.settings.pauseFadeEnabled
                        opacity: enabled ? 1 : 0.45
                        Label { text: Theme.t("settings.playback.fadeDuration"); color: Theme.muted; Layout.preferredWidth: 110 }
                        AppSlider {
                            objectName: "pauseFadeDuration"
                            from: 0.05; to: 5; stepSize: 0.05; decimals: 2; suffix: " " + Theme.t("common.secondsShort")
                            value: app.settings.pauseFadeMs / 1000
                            Layout.fillWidth: true; Layout.maximumWidth: 260
                            onMoved: if (!pressed) app.setSetting("pauseFadeMs", Math.round(value * 1000))
                            onPressedChanged: if (!pressed) app.setSetting("pauseFadeMs", Math.round(value * 1000))
                            Accessible.name: Theme.t("settings.playback.pauseFadeDuration")
                        }
                        AppField {
                            objectName: "pauseFadeSeconds"
                            Layout.preferredWidth: 80
                            text: (app.settings.pauseFadeMs / 1000).toFixed(2)
                            validator: DoubleValidator { bottom: 0.05; top: 5; decimals: 2; locale: "C" }
                            onEditingFinished: {
                                const value = Number(text);
                                if (isFinite(value) && value >= 0.05 && value <= 5) app.setSetting("pauseFadeMs", Math.round(value * 1000));
                                else text = (app.settings.pauseFadeMs / 1000).toFixed(2);
                            }
                            Accessible.name: Theme.t("settings.playback.fadeDurationSeconds")
                        }
                        Label { text: Theme.t("common.secondsShort"); color: Theme.muted }
                    }
                    Rectangle { Layout.fillWidth: true; implicitHeight: 1; color: Theme.separator }
                    AppCheck {
                        objectName: "crossfadeEnabled"
                        text: Theme.t("settings.playback.crossfade")
                        checked: (app.settings.crossfadeMs || 0) > 0
                        onToggled: app.setSetting("crossfadeMs", checked ? 3000 : 0)
                    }
                    RowLayout {
                        Layout.fillWidth: true
                        spacing: 12
                        enabled: (app.settings.crossfadeMs || 0) > 0
                        opacity: enabled ? 1 : 0.45
                        Label { text: Theme.t("settings.playback.transitionFade"); color: Theme.muted; Layout.preferredWidth: 110 }
                        AppSlider {
                            objectName: "crossfadeDuration"
                            from: 1.0; to: 8.0; stepSize: 0.5; decimals: 1; suffix: " " + Theme.t("common.secondsShort")
                            value: Math.max(1.0, (app.settings.crossfadeMs || 3000) / 1000)
                            Layout.fillWidth: true; Layout.maximumWidth: 260
                            onMoved: if (!pressed) app.setSetting("crossfadeMs", Math.round(value * 1000))
                            onPressedChanged: if (!pressed) app.setSetting("crossfadeMs", Math.round(value * 1000))
                            Accessible.name: Theme.t("settings.playback.transitionFadeDuration")
                        }
                        AppField {
                            objectName: "crossfadeSeconds"
                            Layout.preferredWidth: 80
                            text: (Math.max(1000, app.settings.crossfadeMs || 3000) / 1000).toFixed(1)
                            validator: DoubleValidator { bottom: 1.0; top: 8.0; decimals: 1; locale: "C" }
                            onEditingFinished: {
                                const value = Number(text);
                                if (isFinite(value) && value >= 1.0 && value <= 8.0) app.setSetting("crossfadeMs", Math.round(value * 1000));
                                else text = (Math.max(1000, app.settings.crossfadeMs || 3000) / 1000).toFixed(1);
                            }
                            Accessible.name: Theme.t("settings.playback.transitionFadeSeconds")
                        }
                        Label { text: Theme.t("common.secondsShort"); color: Theme.muted }
                    }
                }
            }
            Rectangle {
                Layout.fillWidth: true
                implicitHeight: discordCard.implicitHeight + 36
                radius: 10
                color: Theme.surface
                border.width: 1
                border.color: Theme.separator
                ColumnLayout {
                    id: discordCard
                    anchors.fill: parent
                    anchors.margins: 18
                    spacing: 12
                    RowLayout {
                        Layout.fillWidth: true
                        spacing: 10
                        Label {
                            text: Theme.t("settings.discord.title")
                            color: Theme.text
                            font.pixelSize: 15
                            font.weight: Font.Medium
                            Layout.fillWidth: true
                        }
                        Label {
                            text: app.discord.status
                            color: app.discord.connected ? Theme.accent : Theme.muted
                            font.pixelSize: 12
                        }
                    }
                    AppCheck {
                        objectName: "discordRpcEnabled"
                        text: Theme.t("settings.discord.enable")
                        checked: !!app.settings.discordRpcEnabled
                        onToggled: app.setSetting("discordRpcEnabled", checked)
                    }
                    AppCheck {
                        objectName: "discordRpcLookupCovers"
                        text: Theme.t("settings.discord.lookupCovers")
                        enabled: !!app.settings.discordRpcEnabled
                        checked: app.settings.discordRpcLookupCovers !== false
                        onToggled: app.setSetting("discordRpcLookupCovers", checked)
                    }
                    AppCheck {
                        objectName: "discordRpcUploadCovers"
                        text: Theme.t("settings.discord.uploadCovers")
                        enabled: !!app.settings.discordRpcEnabled
                        checked: !!app.settings.discordRpcUploadCovers
                        onToggled: app.setSetting("discordRpcUploadCovers", checked)
                    }
                    Flow {
                        Layout.fillWidth: true
                        spacing: 10
                        FlatButton {
                            text: Theme.t("settings.discord.refreshCache")
                            glyph: "rotate-ccw"
                            outlined: true
                            enabled: !!app.settings.discordRpcEnabled
                            onClicked: app.discord.clearCoverCache()
                        }
                    }
                    Label {
                        text: Theme.t("settings.discord.desc")
                        color: Theme.muted
                        font.pixelSize: 12
                        Layout.fillWidth: true
                        wrapMode: Text.WordWrap
                    }
                }
            }
        }
    }
    Component {
        id: category3
        ColumnLayout {
            id: storageSection
            spacing: 16
            property string pendingClearFolder: ""
            property string clearStatus: ""
            property string repairStatus: ""
            Component.onDestruction: pane.modalActive = false
            Label {
                text: Theme.t("settings.category.library")
                color: Theme.text
                font.pixelSize: 20
                font.weight: Font.DemiBold
            }
            Rectangle {
                Layout.fillWidth: true
                implicitHeight: foldersCard.implicitHeight + 36
                radius: 10
                color: Theme.surface
                border.width: 1
                border.color: Theme.separator
                ColumnLayout {
                    id: foldersCard
                    anchors.fill: parent
                    anchors.margins: 18
                    spacing: 12
                    Label {
                        text: Theme.t("settings.library.folders")
                        color: Theme.text
                        font.pixelSize: 15
                        font.weight: Font.Medium
                    }
                    RowLayout {
                        Layout.fillWidth: true
                        spacing: 8
                        visible: library.scanning || !!library.status
                        AppBusy { running: library.scanning; visible: running; implicitWidth: 18; implicitHeight: 18 }
                        Label {
                            objectName: "libraryIndexStatus"
                            text: library.status
                            color: Theme.muted
                            font.pixelSize: 12
                            wrapMode: Text.WrapAnywhere
                            Layout.fillWidth: true
                        }
                    }
                    Repeater {
                        model: library.folders
                        Rectangle {
                            required property var modelData
                            Layout.fillWidth: true
                            implicitHeight: folderRow.implicitHeight + 12
                            radius: 8
                            color: Qt.alpha(Theme.hover, 0.35)
                            RowLayout {
                                id: folderRow
                                anchors.fill: parent
                                anchors.leftMargin: 12
                                anchors.rightMargin: 6
                                anchors.topMargin: 6
                                anchors.bottomMargin: 6
                                spacing: 4
                                Label {
                                    text: modelData.path + (modelData.available ? "" : " · " + Theme.t("common.unavailable"))
                                    color: Theme.text
                                    Layout.fillWidth: true
                                    elide: Text.ElideMiddle
                                }
                                FlatButton {
                                    glyph: "folder"
                                    hint: Theme.t("settings.library.locateFolder")
                                    enabled: !app.libraryTools.busy
                                    onClicked: app.libraryTools.chooseFolder(modelData.id)
                                }
                                FlatButton {
                                    glyph: "trash-2"
                                    hint: Theme.t("settings.library.trashFolder")
                                    enabled: modelData.available && !library.scanning && !library.trashing && !app.sync.busy && !app.backup.busy
                                    onClicked: { storageSection.pendingClearFolder = modelData.path; clearFolderDialog.open(); }
                                }
                                FlatButton {
                                    glyph: "x"
                                    hint: Theme.t("settings.library.removeWatchedFolder")
                                    onClicked: library.removeFolder(modelData.id)
                                }
                            }
                        }
                    }
                    Label {
                        visible: library.folders.length === 0
                        text: Theme.t("settings.library.foldersEmpty")
                        color: Theme.muted
                        font.pixelSize: 12
                    }
                    Flow {
                        Layout.fillWidth: true
                        spacing: 10
                        FlatButton {
                            text: Theme.t("settings.library.addFolder")
                            glyph: "folder"
                            outlined: true
                            onClicked: {
                                let path = app.chooseFolder();
                                if (path)
                                    library.addFolder(path);
                            }
                        }
                        FlatButton {
                            text: Theme.t("settings.library.addFiles")
                            glyph: "plus"
                            outlined: true
                            onClicked: app.addFiles()
                        }
                        FlatButton {
                            text: Theme.t("settings.library.rescan")
                            glyph: "rotate-ccw"
                            outlined: true
                            enabled: !library.scanning
                            onClicked: library.rescan()
                        }
                    }
                }
            }
            Rectangle {
                Layout.fillWidth: true
                implicitHeight: downloadCard.implicitHeight + 36
                radius: 10
                color: Theme.surface
                border.width: 1
                border.color: Theme.separator
                ColumnLayout {
                    id: downloadCard
                    anchors.fill: parent
                    anchors.margins: 18
                    spacing: 12
                    Label {
                        text: Theme.t("settings.library.downloadFolder")
                        color: Theme.text
                        font.pixelSize: 15
                        font.weight: Font.Medium
                    }
                    Label {
                        text: app.settings.musicDir
                        color: Theme.muted
                        Layout.fillWidth: true
                        elide: Text.ElideMiddle
                        font.pixelSize: 12
                    }
                    Label {
                        text: Theme.t("settings.library.downloadFolderDesc")
                        color: Theme.muted
                        font.pixelSize: 12
                        wrapMode: Text.WordWrap
                        Layout.fillWidth: true
                    }
                    Label {
                        text: app.recovery.lastSaved > 0
                            ? Theme.t("settings.library.dbLastSaved", {date: Qt.formatDateTime(new Date(app.recovery.lastSaved), Qt.DefaultLocaleShortDate)})
                            : Theme.t("settings.library.dbNotSaved")
                        color: Theme.muted
                        font.pixelSize: 12
                        Layout.fillWidth: true
                    }
                    Label {
                        visible: !!app.recovery.status
                        text: app.recovery.status
                        color: Theme.muted
                        font.pixelSize: 12
                        wrapMode: Text.WordWrap
                        Layout.fillWidth: true
                    }
                    Flow {
                        Layout.fillWidth: true
                        spacing: 10
                        FlatButton {
                            text: Theme.t("settings.library.changeFolder")
                            glyph: "folder"
                            outlined: true
                            onClicked: {
                                let path = app.chooseFolder(app.settings.musicDir);
                                if (path)
                                    app.setSetting("musicDir", path);
                            }
                        }
                        FlatButton {
                            text: app.recovery.saving ? Theme.t("settings.library.savingDb") : Theme.t("settings.library.saveDbNow")
                            glyph: "download"
                            outlined: true
                            enabled: !!app.settings.musicDir && !app.recovery.saving && !library.scanning && !app.backup.busy
                            onClicked: app.recovery.saveNow(false)
                        }
                        FlatButton {
                            text: Theme.t("settings.library.clearFolder")
                            glyph: "trash-2"
                            outlined: true
                            danger: true
                            enabled: !!app.settings.musicDir && !library.scanning && !library.trashing && !app.sync.busy && !app.backup.busy
                            onClicked: { storageSection.pendingClearFolder = app.settings.musicDir; clearFolderDialog.open(); }
                        }
                    }
                    Label {
                        visible: !!storageSection.clearStatus
                        text: storageSection.clearStatus
                        color: Theme.muted
                        font.pixelSize: 12
                        wrapMode: Text.WordWrap
                        Layout.fillWidth: true
                    }
                    Rectangle { Layout.fillWidth: true; implicitHeight: 1; color: Theme.separator }
                    AppCheck {
                        objectName: "useUploaderAsArtistToggle"
                        text: Theme.t("settings.library.useUploaderAsArtist")
                        checked: app.settings.useUploaderAsArtist !== false
                        onToggled: app.setSetting("useUploaderAsArtist", checked)
                    }
                    Label {
                        text: Theme.t("settings.library.useUploaderAsArtistDesc")
                        color: Theme.muted
                        font.pixelSize: 12
                        wrapMode: Text.WordWrap
                        Layout.fillWidth: true
                    }
                }
            }
            Rectangle {
                Layout.fillWidth: true
                implicitHeight: toolsCard.implicitHeight + 36
                radius: 10
                color: Theme.surface
                border.width: 1
                border.color: Theme.separator
                ColumnLayout {
                    id: toolsCard
                    anchors.fill: parent
                    anchors.margins: 18
                    spacing: 12
                    Label {
                        text: Theme.t("settings.library.tools")
                        color: Theme.text
                        font.pixelSize: 15
                        font.weight: Font.Medium
                    }
                    Flow {
                        Layout.fillWidth: true
                        spacing: 10
                        FlatButton { text: Theme.t("settings.library.findMissing"); glyph: "folder"; outlined: true; enabled: !app.libraryTools.busy; onClicked: app.libraryTools.findMissing() }
                        FlatButton { text: Theme.t("settings.library.findDuplicates"); glyph: "list-checks"; outlined: true; enabled: !app.libraryTools.busy; onClicked: app.libraryTools.findDuplicates() }
                        FlatButton {
                            text: Theme.t("settings.library.repairDownloads")
                            glyph: "rotate-ccw"
                            outlined: true
                            enabled: !library.scanning && !library.trashing && !app.sync.busy && !app.backup.busy
                            onClicked: {
                                const res = app.repairDownloadedSongs();
                                storageSection.repairStatus = res.message || "";
                            }
                        }
                        FlatButton {
                            objectName: "reinstateFolderBtn"
                            text: Theme.t("settings.library.reinstateFolder")
                            glyph: "folder"
                            outlined: true
                            enabled: !library.scanning && !library.trashing && !app.sync.busy && !app.backup.busy
                            onClicked: {
                                const path = app.chooseFolder(app.settings.musicDir);
                                if (path) {
                                    const res = app.reinstateFolder(path);
                                    storageSection.repairStatus = res.message || "";
                                }
                            }
                        }
                        FlatButton { text: Theme.t("settings.library.openSystemTrash"); glyph: "trash-2"; outlined: true; onClicked: app.openTrash() }
                    }
                    Label {
                        visible: !!storageSection.repairStatus
                        text: storageSection.repairStatus
                        color: Theme.muted
                        font.pixelSize: 12
                        wrapMode: Text.WordWrap
                        Layout.fillWidth: true
                    }
                }
            }
            Rectangle {
                Layout.fillWidth: true
                implicitHeight: playlistsCard.implicitHeight + 36
                radius: 10
                color: Theme.surface
                border.width: 1
                border.color: Theme.separator
                ColumnLayout {
                    id: playlistsCard
                    anchors.fill: parent
                    anchors.margins: 18
                    spacing: 10
                    Label {
                        text: Theme.t("settings.library.playlists")
                        color: Theme.text
                        font.pixelSize: 15
                        font.weight: Font.Medium
                    }
                    AppCheck {
                        objectName: "allowPlaylistDuplicates"
                        text: Theme.t("settings.library.allowDuplicates")
                        checked: !!app.settings.allowPlaylistDuplicates
                        onToggled: app.setSetting("allowPlaylistDuplicates", checked)
                    }
                    Label {
                        text: Theme.t("settings.library.allowDuplicatesDesc")
                        color: Theme.muted
                        font.pixelSize: 12
                        Layout.fillWidth: true
                        wrapMode: Text.WordWrap
                    }
                }
            }
            AppDialog {
                id: clearFolderDialog
                anchors.centerIn: Overlay.overlay
                width: Math.min(pane.width - 40, 460)
                title: Theme.t("settings.library.clearFolderTitle")
                standardButtons: Dialog.Cancel
                onOpenedChanged: pane.modalActive = opened
                ColumnLayout {
                    width: parent.width
                    spacing: 12
                    Label {
                        text: storageSection.pendingClearFolder
                        color: Theme.text
                        wrapMode: Text.WrapAnywhere
                        Layout.fillWidth: true
                    }
                    Label {
                        text: Theme.t("settings.library.clearFolderDesc")
                        color: Theme.muted
                        wrapMode: Text.WordWrap
                        Layout.fillWidth: true
                    }
                    FlatButton {
                        text: Theme.t("settings.library.moveSongsToTrash")
                        glyph: "trash-2"
                        outlined: true
                        danger: true
                        Layout.alignment: Qt.AlignRight
                        onClicked: {
                            const res = app.clearMusicFolder(storageSection.pendingClearFolder);
                            storageSection.clearStatus = res.message || "";
                            clearFolderDialog.close();
                        }
                    }
                }
            }
        }
    }
    Component {
        id: category4
        ColumnLayout {
            spacing: 16
            SyncSettings { Layout.fillWidth: true }
        }
    }
    Component {
        id: category5
        ColumnLayout {
            spacing: 16
            BackupSettings { Layout.fillWidth: true }
        }
    }
    Component {
        id: category6
        ColumnLayout {
            spacing: 16
            Component.onDestruction: pane.modalActive = false
            KeyboardShortcuts {
                Layout.fillWidth: true
                onRecordingChanged: pane.modalActive = recording
            }
        }
    }
    Component {
        id: category7
        ColumnLayout {
            id: aboutSection
            spacing: 16
            property string resetStatus: ""
            Component.onDestruction: pane.modalActive = false
            Label {
                text: Theme.t("settings.category.about")
                color: Theme.text
                font.pixelSize: 20
                font.weight: Font.DemiBold
            }
            Rectangle {
                Layout.fillWidth: true
                implicitHeight: updateCard.implicitHeight + 36
                radius: 10
                color: Theme.surface
                border.width: 1
                border.color: Theme.separator
                ColumnLayout {
                    id: updateCard
                    anchors.fill: parent
                    anchors.margins: 18
                    spacing: 12
                    Label {
                        text: Theme.t("update.title")
                        color: Theme.text
                        font.pixelSize: 15
                        font.weight: Font.Medium
                    }
                    Label {
                        text: Theme.t("update.desc")
                        color: Theme.muted
                        font.pixelSize: 12
                        wrapMode: Text.WordWrap
                        Layout.fillWidth: true
                    }
                    AppCheck {
                        text: Theme.t("update.notify")
                        checked: app.settings.updateNotifications !== false
                        onToggled: app.setSetting("updateNotifications", checked)
                    }
                    RowLayout {
                        Layout.fillWidth: true
                        spacing: 10
                        FlatButton {
                            text: app.updateInfo.checking ? Theme.t("update.checking") : Theme.t("update.check")
                            glyph: "rotate-ccw"
                            outlined: true
                            enabled: !app.updateInfo.checking
                            onClicked: app.checkForUpdates(true)
                        }
                        FlatButton {
                            visible: !!app.updateInfo.available
                            text: Theme.t("update.viewVersion", {version: app.updateInfo.version || ""})
                            glyph: "external-link"
                            primary: true
                            onClicked: app.openReleasePage()
                        }
                    }
                    Label {
                        visible: !!(app.updateInfo.status)
                        text: app.updateInfo.status || ""
                        color: app.updateInfo.available ? Theme.accent : Theme.muted
                        font.pixelSize: 12
                        wrapMode: Text.WordWrap
                        Layout.fillWidth: true
                    }
                }
            }
            Rectangle {
                Layout.fillWidth: true
                implicitHeight: aboutCard.implicitHeight + 40
                radius: 10
                color: Theme.surface
                border.width: 1
                border.color: Theme.separator
                ColumnLayout {
                    id: aboutCard
                    anchors.fill: parent
                    anchors.margins: 20
                    spacing: 16
                    RowLayout {
                        Layout.fillWidth: true
                        spacing: 18
                        Image {
                            source: "qrc:/assets/brand/silly-cat.png"
                            sourceSize: Qt.size(Math.round(160 * Screen.devicePixelRatio), Math.round(160 * Screen.devicePixelRatio))
                            smooth: true
                            mipmap: false
                            Layout.preferredWidth: 80
                            Layout.preferredHeight: 80
                            fillMode: Image.PreserveAspectFit
                        }
                        ColumnLayout {
                            Layout.fillWidth: true
                            spacing: 4
                            Label {
                                text: "SillyPlayer"
                                color: Theme.text
                                font.pixelSize: 18
                                font.weight: Font.DemiBold
                            }
                            Label {
                                text: "Silly Cat Productions"
                                color: Theme.text
                                font.pixelSize: 13
                            }
                            Label {
                                text: Theme.t("settings.about.version", {version: Qt.application.version})
                                color: Theme.muted
                                font.pixelSize: 12
                            }
                        }
                    }
                    Rectangle { Layout.fillWidth: true; implicitHeight: 1; color: Theme.separator }
                    Flow {
                        Layout.fillWidth: true
                        spacing: 10
                        FlatButton {
                            objectName: "aboutGithubLink"
                            text: Theme.t("settings.about.github")
                            glyph: "external-link"
                            outlined: true
                            onClicked: Qt.openUrlExternally("https://github.com/Luis-Tanese/SillyPlayer")
                        }
                        FlatButton {
                            objectName: "aboutDiscordLink"
                            text: Theme.t("settings.about.discord")
                            glyph: "external-link"
                            outlined: true
                            onClicked: Qt.openUrlExternally("https://discord.gg/Nh6yb6fvrU")
                        }
                    }
                    Rectangle { Layout.fillWidth: true; implicitHeight: 1; color: Theme.separator }
                    AppCheck {
                        objectName: "developerModeEnabled"
                        text: Theme.t("settings.about.developerMode")
                        checked: !!app.settings.developerMode
                        onToggled: app.setSetting("developerMode", checked)
                    }
                    RowLayout {
                        Layout.fillWidth: true
                        spacing: 10
                        FlatButton {
                            text: Theme.t("settings.about.exit")
                            glyph: "x"
                            outlined: true
                            danger: true
                            onClicked: Qt.quit()
                        }
                    }
                }
            }
            Rectangle {
                visible: !!app.settings.developerMode
                Layout.fillWidth: true
                implicitHeight: devCard.implicitHeight + 36
                radius: 10
                color: Theme.surface
                border.width: 1
                border.color: Theme.separator
                ColumnLayout {
                    id: devCard
                    anchors.fill: parent
                    anchors.margins: 18
                    spacing: 12
                    Label {
                        text: Theme.t("settings.about.devTools")
                        color: Theme.text
                        font.pixelSize: 15
                        font.weight: Font.Medium
                    }
                    Label {
                        text: Theme.t("settings.about.resetDesktopDesc")
                        color: Theme.muted
                        font.pixelSize: 12
                        wrapMode: Text.WordWrap
                        Layout.fillWidth: true
                    }
                    FlatButton {
                        objectName: "resetDesktopLibraryButton"
                        text: Theme.t("settings.about.resetDesktop")
                        glyph: "trash-2"
                        outlined: true
                        danger: true
                        enabled: !library.scanning && !library.trashing && !app.sync.busy && !app.backup.busy
                        onClicked: {
                            resetConfirmField.text = "";
                            resetRemoveCache.checked = false;
                            resetLibraryDialog.open();
                        }
                    }
                    Label {
                        visible: !!aboutSection.resetStatus
                        text: aboutSection.resetStatus
                        color: Theme.muted
                        font.pixelSize: 12
                        wrapMode: Text.WordWrap
                        Layout.fillWidth: true
                    }
                }
            }
            AppDialog {
                id: resetLibraryDialog
                objectName: "resetDesktopLibraryDialog"
                anchors.centerIn: Overlay.overlay
                width: Math.min(pane.width - 40, 460)
                title: Theme.t("settings.about.resetDesktopTitle")
                standardButtons: Dialog.Cancel
                onOpenedChanged: pane.modalActive = opened
                ColumnLayout {
                    width: parent.width
                    spacing: 12
                    Label {
                        text: Theme.t("settings.about.resetDesktopConfirmDesc")
                        color: Theme.muted
                        font.pixelSize: 12
                        wrapMode: Text.WordWrap
                        Layout.fillWidth: true
                    }
                    AppCheck {
                        id: resetRemoveCache
                        text: Theme.t("settings.about.resetDesktopCache")
                        checked: false
                    }
                    AppField {
                        id: resetConfirmField
                        placeholderText: Theme.t("settings.about.typeReset")
                        Layout.fillWidth: true
                    }
                    FlatButton {
                        text: Theme.t("settings.about.resetDesktop")
                        glyph: "trash-2"
                        danger: true
                        primary: true
                        enabled: resetConfirmField.text === "RESET"
                        Layout.alignment: Qt.AlignRight
                        onClicked: {
                            const res = app.resetDesktopLibrary(resetRemoveCache.checked);
                            aboutSection.resetStatus = res.message || "";
                            resetLibraryDialog.close();
                        }
                    }
                }
            }
        }
    }
}
