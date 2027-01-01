import QtQuick
import QtQuick.Controls
import QtQuick.Layouts
import QtQuick.Window
import "MenuIcons.js" as MenuIcons

Item {
    id: pane
    objectName: "settingsPane"
    required property var shell
    property string category: "Appearance"
    property bool modalActive: false
    onCategoryChanged: if (Theme.pinnedHelp) Theme.pinnedHelp.dismiss()
    readonly property var categories: ["Appearance", "Playback", "Library and storage", "Phone sync", "Backup and restore", "Keyboard shortcuts", "About"]
    readonly property var categoryKeys: ["settings.category.appearance", "settings.category.playback", "settings.category.library", "settings.category.sync", "settings.category.backup", "settings.category.shortcuts", "settings.category.about"]
    readonly property bool wide: width >= 820
    RowLayout {
        anchors.fill: parent
        anchors.margins: Theme.pageMargin(pane.width)
        spacing: 16
        ScrollView {
            Layout.preferredWidth: pane.wide ? Math.min(280, Math.round(212 * Math.max(1.0, Theme.fontScale))) : pane.width
            Layout.fillHeight: true
            visible: pane.wide || !pane.category
            contentWidth: availableWidth
            clip: true
            onContentItemChanged: Theme.tuneScroll(this)
            Component.onCompleted: Theme.tuneScroll(this)
            ColumnLayout {
                width: parent.width
                spacing: 4
                Label {
                    text: Theme.t("settings.title")
                    color: Theme.text
                    font.pixelSize: Theme.titleSize
                    font.weight: Font.DemiBold
                    Layout.leftMargin: 12
                    Layout.bottomMargin: 12
                }
                Repeater {
                    model: pane.categories
                    FlatButton {
                        required property string modelData
                        required property int index
                        id: categoryButton
                        objectName: "settingsCategory" + index
                        contentItem: RowLayout {
                            spacing: 10
                            AppIcon { glyph: categoryButton.glyph; color: pane.category === modelData ? Theme.accent : Theme.muted; Layout.preferredWidth: 18; Layout.preferredHeight: 18 }
                            Label { text: Theme.t(pane.categoryKeys[index]); color: pane.category === modelData ? Theme.accent : Theme.text; font.pixelSize: Theme.fs(13); font.weight: pane.category === modelData ? Font.Medium : Font.Normal; Layout.fillWidth: true; elide: Text.ElideRight }
                        }
                        text: Theme.t(pane.categoryKeys[index])
                        glyph: MenuIcons.glyphs[pane.categoryKeys[index]] || ""
                        checked: pane.category === modelData
                        Layout.fillWidth: true
                        leftPadding: 12
                        rightPadding: 12
                        onClicked: { pane.category = modelData; Theme.resetScroll(settingsScroll); }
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
                onContentItemChanged: Theme.tuneScroll(this)
                Component.onCompleted: Theme.tuneScroll(this)
                Item {
                    width: settingsScroll.availableWidth
                    implicitHeight: sectionLoader.implicitHeight + 24
                    Loader {
                        id: sectionLoader
                        width: Math.min(parent.width - 8, Math.round(720 * Math.max(1.0, Theme.fontScale)))
                        sourceComponent: [category0, category2, category3, category4, category5, category6, category7][pane.categories.indexOf(pane.category)] || null
                    }
                }
            }
        }
    }
    Component {
        id: category0
        ColumnLayout {
            spacing: Theme.pageGap
            Label {
                text: Theme.t("settings.category.appearance")
                color: Theme.text
                font.pixelSize: Theme.titleSize
                font.weight: Font.DemiBold
            }
            Rectangle {
                Layout.fillWidth: true
                implicitHeight: appearanceCard.implicitHeight + Theme.cardPadding * 2
                radius: 10
                color: Theme.surface
                border.width: 1
                border.color: Theme.separator
                ColumnLayout {
                    id: appearanceCard
                    property string fontMessage: ""
                    property string languageMessage: ""
                    anchors.fill: parent
                    anchors.margins: Theme.cardPadding
                    spacing: 8
                    GridLayout {
                        Layout.fillWidth: true
                        columns: 2
                        columnSpacing: 12
                        rowSpacing: 6
                        Label { text: Theme.t("settings.appearance.palette"); color: Theme.muted }
                        Label { text: Theme.t("settings.appearance.mode"); color: Theme.muted }
                        AppCombo {
                            model: Object.keys(Theme.palettes)
                            currentIndex: model.indexOf(Theme.canonicalPalette(app.settings.palette))
                            Layout.fillWidth: true
                            onActivated: app.setSetting("palette", currentText)
                        }
                        AppCombo {
                            model: [Theme.t("settings.appearance.mode.dark"), Theme.t("settings.appearance.mode.light")]
                            currentIndex: app.settings.light ? 1 : 0
                            Layout.fillWidth: true
                            onActivated: app.setSetting("light", currentIndex === 1)
                        }
                    }
                    RowLayout {
                        Label { text: Theme.t("settings.appearance.font.label"); color: Theme.muted }
                        HelpButton { explanation: Theme.t("settings.appearance.font.desc") }
                    }
                    RowLayout {
                        Layout.fillWidth: true; spacing: 6
                        AppCombo {
                            id: fontCombo; objectName: "fontSelector"; Layout.fillWidth: true
                            property var entries: { void app.fonts.revision; void i18n.revision; return app.fonts.options || []; }
                            model: entries.map(e => e.kind === "default" ? Theme.t("settings.appearance.font.default", {name: e.family})
                                : e.kind === "system" ? Theme.t("settings.appearance.font.system")
                                : e.kind === "custom" ? Theme.t("settings.appearance.font.customEntry", {name: e.family}) : e.family)
                            currentIndex: { void app.fonts.revision; const idx = entries.findIndex(e => e.id === (app.fonts.selectedId || "default")); return idx >= 0 ? idx : 0; }
                            onActivated: i => { if (entries[i] && entries[i].id) { app.fonts.selectFont(entries[i].id); appearanceCard.fontMessage = ""; } }
                        }
                        FlatButton {
                            objectName: "importFontButton"
                            hint: Theme.t("settings.appearance.font.import")
                            text: appearanceCard.width >= 600 ? hint : ""
                            glyph: "plus"
                            onClicked: {
                                const res = app.fonts.importFontFile();
                                if (res && res.ok) appearanceCard.fontMessage = Theme.t("settings.appearance.font.imported", {name: res.family || res.fileName || ""});
                                else if (res && !res.cancelled && res.message) appearanceCard.fontMessage = res.message;
                            }
                        }
                        FlatButton {
                            objectName: "removeFontButton"; glyph: "trash-2"; hint: Theme.t("settings.appearance.font.remove"); danger: true
                            visible: (app.fonts.selectedId || "").startsWith("custom:")
                            onClicked: { app.fonts.removeCustomFont((app.fonts.selectedId || "").slice(7)); appearanceCard.fontMessage = ""; }
                        }
                        FlatButton { glyph: "folder"; hint: Theme.t("settings.appearance.font.openFolder"); onClicked: app.fonts.openFontsFolder() }
                        FlatButton { glyph: "refresh-cw"; hint: Theme.t("settings.appearance.font.reload"); onClicked: app.fonts.reload() }
                    }
                    Label { visible: appearanceCard.fontMessage.length > 0; text: appearanceCard.fontMessage; color: Theme.accent; font.pixelSize: Theme.fs(12); wrapMode: Text.WordWrap; Layout.fillWidth: true }
                    RowLayout {
                        Label { text: Theme.t("settings.appearance.language.label"); color: Theme.muted }
                        HelpButton { explanation: Theme.t("settings.appearance.language.customHint") }
                    }
                    RowLayout {
                        Layout.fillWidth: true
                        spacing: 6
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
                            Layout.fillWidth: true
                            onActivated: function(index) {
                                const entry = i18n.languages[index];
                                if (entry && entry.code) {
                                    app.setSetting("language", entry.code);
                                    appearanceCard.languageMessage = "";
                                }
                            }
                        }
                        FlatButton {
                            objectName: "importLocaleButton"
                            hint: Theme.t("settings.appearance.language.import")
                            text: appearanceCard.width >= 600 ? hint : ""
                            glyph: "plus"
                            onClicked: {
                                const res = i18n.importLocaleFile();
                                if (res && res.ok) {
                                    app.setSetting("language", res.code);
                                    appearanceCard.languageMessage = Theme.t("settings.appearance.language.imported", {name: res.name || res.code || ""});
                                } else if (res && !res.cancelled && res.message) {
                                    appearanceCard.languageMessage = res.message;
                                }
                            }
                        }
                        FlatButton {
                            objectName: "openLocalesFolderButton"
                            glyph: "folder"
                            hint: Theme.t("settings.appearance.language.openFolder")
                            onClicked: i18n.openLocalesFolder()
                        }
                        FlatButton {
                            glyph: "refresh-cw"
                            hint: Theme.t("settings.appearance.language.reload")
                            onClicked: i18n.reload()
                        }
                    }
                    Label { visible: appearanceCard.languageMessage.length > 0; text: appearanceCard.languageMessage; color: Theme.accent; font.pixelSize: Theme.fs(12); wrapMode: Text.WordWrap; Layout.fillWidth: true }
                    AppCheck {
                        objectName: "cropArtworkToggle"
                        Layout.topMargin: 4
                        text: Theme.t("settings.appearance.cropArtwork")
                        help: Theme.t("settings.appearance.cropArtwork.desc")
                        checked: app.settings.cropArtwork !== undefined ? !!app.settings.cropArtwork : true
                        onToggled: app.setSetting("cropArtwork", checked)
                    }
                    RowLayout {
                        Layout.fillWidth: true
                        spacing: 8
                        AppCheck {
                            objectName: "followSystemFontSizeToggle"
                            text: Theme.t("settings.appearance.followSystemFontSize")
                            help: Theme.t("settings.appearance.followSystemFontSize.desc")
                            checked: !!app.settings.followSystemFontSize
                            onToggled: app.setSetting("followSystemFontSize", checked)
                        }
                        Label {
                            visible: !!app.settings.followSystemFontSize
                            text: Math.round(app.fonts.systemFontScale * 100) + "%"
                            color: Theme.muted
                            font.pixelSize: Theme.detailSize
                        }
                    }
                }
            }
        }
    }
    Component {
        id: category2
        ColumnLayout {
            spacing: Theme.pageGap
            Component.onDestruction: pane.modalActive = false
            Label {
                text: Theme.t("settings.category.playback")
                color: Theme.text
                font.pixelSize: Theme.titleSize
                font.weight: Font.DemiBold
            }
            Rectangle {
                Layout.fillWidth: true
                implicitHeight: audioCard.implicitHeight + Theme.cardPadding * 2
                radius: 10
                color: Theme.surface
                border.width: 1
                border.color: Theme.separator
                ColumnLayout {
                    id: audioCard
                    anchors.fill: parent
                    anchors.margins: Theme.cardPadding
                    spacing: 8
                    Label {
                        text: Theme.t("settings.playback.audioTransitions")
                        color: Theme.text
                        font.pixelSize: Theme.fs(15)
                        font.weight: Font.Medium
                    }
                    Flow {
                        Layout.fillWidth: true
                        spacing: 10
                        FlatButton {
                            text: Theme.t("player.eq")
                            glyph: MenuIcons.glyphs["player.eq"]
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
                    RowLayout {
                        Layout.fillWidth: true; spacing: 10
                        property var deviceList: app.audioDevices()
                        Label { text: Theme.t("settings.playback.outputDevice"); color: Theme.muted; Layout.preferredWidth: 120 }
                        AppCombo {
                            id: outputDeviceCombo; objectName: "audioDeviceCombo"; Layout.fillWidth: true
                            model: parent.deviceList.map(d => d.description)
                            currentIndex: { const idx = parent.deviceList.findIndex(d => d.name === (app.settings.audioDevice || "auto")); return idx >= 0 ? idx : 0; }
                            onActivated: i => { if (parent.deviceList[i] && parent.deviceList[i].name) app.setAudioDevice(parent.deviceList[i].name); }
                        }
                        FlatButton { glyph: "refresh-cw"; hint: Theme.t("common.refresh"); outlined: true; onClicked: parent.deviceList = app.audioDevices() }
                    }
                    Rectangle { Layout.fillWidth: true; implicitHeight: 1; color: Theme.separator }
                    RowLayout {
                        Layout.fillWidth: true
                        Label { text: Theme.t("settings.playback.replayGain"); color: Theme.muted }
                        HelpButton { explanation: Theme.t("settings.playback.replayGainHelp") }
                        AppCombo {
                            objectName: "replayGainMode"
                            Layout.fillWidth: true
                            readonly property var modes: ["off", "track", "album"]
                            model: [Theme.t("settings.playback.replayGainOff"), Theme.t("settings.playback.replayGainTrack"), Theme.t("settings.playback.replayGainAlbum")]
                            currentIndex: Math.max(0, modes.indexOf(app.settings.replayGainMode))
                            Accessible.name: Theme.t("settings.playback.replayGain")
                            onActivated: app.setSetting("replayGainMode", modes[currentIndex])
                        }
                    }
                    AppCheck {
                        objectName: "smartShuffleEnabled"
                        text: Theme.t("settings.playback.smartShuffle")
                        help: Theme.t("settings.playback.smartShuffle.desc")
                        checked: !!app.settings.smartShuffle
                        onToggled: app.setSetting("smartShuffle", checked)
                    }
                    Flow {
                        visible: !!app.settings.smartShuffle
                        Layout.fillWidth: true
                        spacing: 8
                        FlatButton {
                            objectName: "songBlacklist"
                            text: Theme.t("settings.shuffle.songs") + " (" + (app.settings.excludedShuffleTracks || []).length + ")"
                            outlined: true
                            onClicked: blacklist.edit(false)
                        }
                        FlatButton {
                            objectName: "artistBlacklist"
                            text: Theme.t("settings.shuffle.artists") + " (" + (app.settings.excludedShuffleArtists || []).length + ")"
                            outlined: true
                            onClicked: blacklist.edit(true)
                        }
                    }
                    ShuffleBlacklist { id: blacklist; onOpenedChanged: pane.modalActive = opened }
                    AppCheck {
                        objectName: "pauseFadeEnabled"
                        text: Theme.t("settings.playback.pauseFade")
                        help: Theme.t("settings.playback.pauseFade.desc")
                        checked: app.settings.pauseFadeEnabled
                        onToggled: app.setSetting("pauseFadeEnabled", checked)
                    }
                    RowLayout {
                        Layout.fillWidth: true
                        spacing: 12
                        visible: app.settings.pauseFadeEnabled
                        Label { text: Theme.t("settings.playback.fadeDuration"); color: Theme.muted; Layout.preferredWidth: 120 }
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
                            id: pauseFadeSecondsField
                            objectName: "pauseFadeSeconds"
                            Layout.preferredWidth: 80
                            validator: DoubleValidator { bottom: 0.05; top: 5; decimals: 2; locale: "C" }
                            Binding {
                                target: pauseFadeSecondsField
                                property: "text"
                                value: (app.settings.pauseFadeMs / 1000).toFixed(2)
                                when: !pauseFadeSecondsField.activeFocus
                                restoreMode: Binding.RestoreNone
                            }
                            onEditingFinished: {
                                const value = Number(text);
                                if (isFinite(value) && value >= 0.05 && value <= 5) app.setSetting("pauseFadeMs", Math.round(value * 1000));
                            }
                            Accessible.name: Theme.t("settings.playback.fadeDurationSeconds")
                        }
                        Label { text: Theme.t("common.secondsShort"); color: Theme.muted }
                    }
                    AppCheck {
                        objectName: "crossfadeEnabled"
                        text: Theme.t("settings.playback.crossfade")
                        help: Theme.t("settings.playback.crossfade.desc")
                        checked: (app.settings.crossfadeMs || 0) > 0
                        onToggled: app.setSetting("crossfadeMs", checked ? 3000 : 0)
                    }
                    RowLayout {
                        Layout.fillWidth: true
                        spacing: 12
                        visible: (app.settings.crossfadeMs || 0) > 0
                        Label { text: Theme.t("settings.playback.transitionFade"); color: Theme.muted; Layout.preferredWidth: 120 }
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
                            id: crossfadeSecondsField
                            objectName: "crossfadeSeconds"
                            Layout.preferredWidth: 80
                            validator: DoubleValidator { bottom: 1.0; top: 8.0; decimals: 1; locale: "C" }
                            Binding {
                                target: crossfadeSecondsField
                                property: "text"
                                value: (Math.max(1000, app.settings.crossfadeMs || 3000) / 1000).toFixed(1)
                                when: !crossfadeSecondsField.activeFocus
                                restoreMode: Binding.RestoreNone
                            }
                            onEditingFinished: {
                                const value = Number(text);
                                if (isFinite(value) && value >= 1.0 && value <= 8.0) app.setSetting("crossfadeMs", Math.round(value * 1000));
                            }
                            Accessible.name: Theme.t("settings.playback.transitionFadeSeconds")
                        }
                        Label { text: Theme.t("common.secondsShort"); color: Theme.muted }
                    }
                }
            }
            Rectangle {
                Layout.fillWidth: true
                implicitHeight: lyricsCard.implicitHeight + Theme.cardPadding * 2
                radius: 10
                color: Theme.surface
                border.color: Theme.separator
                ColumnLayout {
                    id: lyricsCard
                    anchors.fill: parent
                    anchors.margins: Theme.cardPadding
                    spacing: 8
                    Label { text: Theme.t("settings.lyrics.title"); color: Theme.text; font.pixelSize: Theme.fs(15); font.weight: Font.Medium }
                    AppCheck {
                        objectName: "autoFetchLyrics"
                        text: Theme.t("settings.lyrics.autoFetch")
                        help: Theme.t("settings.lyrics.autoFetchHelp")
                        checked: app.settings.autoFetchLyrics !== false
                        onToggled: app.setSetting("autoFetchLyrics", checked)
                    }
                    Label {
                        Layout.fillWidth: true
                        visible: app.settings.autoFetchLyrics !== false && !app.settings.privateMode
                        text: Theme.t("settings.lyrics.privacy")
                        wrapMode: Text.Wrap
                        color: Theme.muted
                        font.pixelSize: Theme.fs(12)
                    }
                    AppCheck {
                        objectName: "saveLyricsSidecar"
                        text: Theme.t("settings.lyrics.saveSidecar")
                        help: Theme.t("settings.lyrics.saveSidecarHelp")
                        checked: app.settings.saveLyricsSidecar !== false
                        onToggled: app.setSetting("saveLyricsSidecar", checked)
                    }
                    AppCheck {
                        objectName: "embedLyricsInTags"
                        text: Theme.t("settings.lyrics.embed")
                        help: Theme.t("settings.lyrics.embedHelp")
                        checked: !!app.settings.embedLyricsInTags
                        onToggled: app.setSetting("embedLyricsInTags", checked)
                    }
                }
            }
            Rectangle {
                Layout.fillWidth: true
                implicitHeight: discordCard.implicitHeight + Theme.cardPadding * 2
                radius: 10
                color: Theme.surface
                border.width: 1
                border.color: Theme.separator
                ColumnLayout {
                    id: discordCard
                    anchors.fill: parent
                    anchors.margins: Theme.cardPadding
                    spacing: 8
                    RowLayout {
                        Layout.fillWidth: true
                        spacing: 10
                        Label {
                            text: Theme.t("settings.discord.title")
                            color: Theme.text
                            font.pixelSize: Theme.fs(15)
                            font.weight: Font.Medium
                            Layout.fillWidth: true
                        }
                        Label {
                            visible: !!app.settings.discordRpcEnabled
                            text: app.discord.status
                            color: app.discord.connected ? Theme.accent : Theme.muted
                            font.pixelSize: Theme.fs(12)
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
                        help: Theme.t("settings.discord.lookupHelp")
                        text: Theme.t("settings.discord.lookupCovers")
                        visible: !!app.settings.discordRpcEnabled
                        checked: app.settings.discordRpcLookupCovers !== false
                        onToggled: app.setSetting("discordRpcLookupCovers", checked)
                    }
                    AppCheck {
                        objectName: "discordRpcUploadCovers"
                        text: Theme.t("settings.discord.uploadCovers")
                        visible: !!app.settings.discordRpcEnabled
                        checked: !!app.settings.discordRpcUploadCovers
                        onToggled: app.setSetting("discordRpcUploadCovers", checked)
                    }
                    FlatButton {
                        text: Theme.t("settings.discord.refreshCache")
                        glyph: "refresh-cw"
                        outlined: true
                        visible: !!app.settings.discordRpcEnabled
                        onClicked: app.discord.clearCoverCache()
                    }
                    Label {
                        visible: !!app.settings.discordRpcEnabled
                        text: Theme.t("settings.discord.desc")
                        color: Theme.muted
                        font.pixelSize: Theme.fs(12)
                        Layout.fillWidth: true
                        wrapMode: Text.WordWrap
                    }
                }
            }
            Rectangle {
                Layout.fillWidth: true; implicitHeight: scrobbleCard.implicitHeight + Theme.cardPadding * 2; radius: 10
                color: Theme.surface; border.width: 1; border.color: Theme.separator
                ColumnLayout {
                    id: scrobbleCard; anchors.fill: parent; anchors.margins: Theme.cardPadding; spacing: 8
                    RowLayout {
                        Layout.fillWidth: true; spacing: 10
                        Label { text: Theme.t("settings.scrobble.title"); color: Theme.text; font.pixelSize: Theme.fs(15); font.weight: Font.Medium; Layout.fillWidth: true }
                        Label { visible: app.scrobbler.queuedCount > 0; text: Theme.t("settings.scrobble.queued", {count: app.scrobbler.queuedCount}); color: Theme.muted; font.pixelSize: Theme.fs(12) }
                    }
                    AppCheck {
                        objectName: "privateModeToggle"
                        text: Theme.t("settings.scrobble.privateMode")
                        help: Theme.t("settings.scrobble.privateMode.desc")
                        checked: !!app.settings.privateMode
                        onToggled: app.setSetting("privateMode", checked)
                    }
                    function syncScrobbleFields() {
                        if (!lbTokenField.activeFocus) lbTokenField.text = app.settings.listenBrainzToken || "";
                        if (!lbUrlField.activeFocus) lbUrlField.text = app.settings.listenBrainzUrl || "https://api.listenbrainz.org";
                        if (!lfmKeyField.activeFocus) lfmKeyField.text = app.settings.lastFmApiKey || "";
                        if (!lfmSecretField.activeFocus) lfmSecretField.text = app.settings.lastFmApiSecret || "";
                    }
                    Component.onCompleted: syncScrobbleFields()
                    Connections {
                        target: app
                        function onSettingsChanged() { scrobbleCard.syncScrobbleFields(); }
                    }
                    Connections {
                        target: app.scrobbler
                        function onCredentialsChanged() {
                            if (app.settings.lastFmSessionKey) lfmPassField.text = "";
                        }
                    }
                    AppCheck { objectName: "listenBrainzToggle"; text: Theme.t("settings.scrobble.listenBrainz"); help: Theme.t("settings.scrobble.listenBrainzHelp"); checked: !!app.settings.listenBrainzEnabled; onToggled: app.setSetting("listenBrainzEnabled", checked) }
                    RowLayout {
                        Layout.fillWidth: true; spacing: 8; visible: !!app.settings.listenBrainzEnabled
                        AppField { id: lbTokenField; objectName: "listenBrainzTokenField"; Layout.fillWidth: true; echoMode: TextInput.Password; placeholderText: Theme.t("settings.scrobble.listenBrainzToken"); onEditingFinished: app.setSetting("listenBrainzToken", text.trim()) }
                        FlatButton {
                            objectName: "listenBrainzVerifyButton"
                            text: Theme.t("settings.scrobble.verify")
                            outlined: true
                            enabled: !app.scrobbler.lbBusy
                            onClicked: {
                                app.setSettings({"listenBrainzToken": lbTokenField.text.trim(), "listenBrainzUrl": lbUrlField.text.trim() || "https://api.listenbrainz.org"});
                                app.scrobbler.testListenBrainz();
                            }
                        }
                    }
                    AppField { id: lbUrlField; objectName: "listenBrainzUrlField"; Layout.fillWidth: true; visible: !!app.settings.listenBrainzEnabled; placeholderText: "https://api.listenbrainz.org"; onEditingFinished: app.setSetting("listenBrainzUrl", text.trim() || "https://api.listenbrainz.org") }
                    Label {
                        objectName: "listenBrainzStatusLabel"
                        visible: !!app.settings.listenBrainzEnabled && !!app.scrobbler.lbStatus
                        text: app.scrobbler.lbStatus
                        color: app.scrobbler.lbError ? Theme.danger : app.scrobbler.lbBusy ? Theme.muted : Theme.accent
                        font.pixelSize: Theme.detailSize
                        wrapMode: Text.WordWrap
                        Layout.fillWidth: true
                    }
                    AppCheck { objectName: "lastFmToggle"; text: Theme.t("settings.scrobble.lastFm"); help: Theme.t("settings.scrobble.lastFm.desc"); checked: !!app.settings.lastFmEnabled; onToggled: app.setSetting("lastFmEnabled", checked) }
                    ColumnLayout {
                        Layout.fillWidth: true; spacing: 8; visible: !!app.settings.lastFmEnabled
                        RowLayout {
                            Layout.fillWidth: true; spacing: 8
                            AppField { id: lfmKeyField; objectName: "lastFmApiKeyField"; Layout.fillWidth: true; placeholderText: Theme.t("settings.scrobble.lastFmApiKey"); onEditingFinished: app.setSetting("lastFmApiKey", text.trim()) }
                            AppField { id: lfmSecretField; objectName: "lastFmApiSecretField"; Layout.fillWidth: true; echoMode: TextInput.Password; placeholderText: Theme.t("settings.scrobble.lastFmApiSecret"); onEditingFinished: app.setSetting("lastFmApiSecret", text.trim()) }
                        }
                        RowLayout {
                            Layout.fillWidth: true; spacing: 8; visible: !(app.settings.lastFmSessionKey || "")
                            AppField { id: lfmUserField; objectName: "lastFmUserField"; Layout.fillWidth: true; placeholderText: Theme.t("settings.scrobble.lastFmUser") }
                            AppField { id: lfmPassField; objectName: "lastFmPassField"; Layout.fillWidth: true; echoMode: TextInput.Password; placeholderText: Theme.t("settings.scrobble.lastFmPass") }
                            FlatButton {
                                objectName: "lastFmConnectButton"
                                text: Theme.t("settings.scrobble.connect"); primary: true
                                enabled: !app.scrobbler.lfmBusy
                                onClicked: {
                                    app.setSettings({"lastFmApiKey": lfmKeyField.text.trim(), "lastFmApiSecret": lfmSecretField.text.trim()});
                                    app.scrobbler.authenticateLastFm(lfmUserField.text.trim(), lfmPassField.text);
                                }
                            }
                        }
                        RowLayout {
                            Layout.fillWidth: true; spacing: 8; visible: !!(app.settings.lastFmSessionKey || "")
                            Label { text: Theme.t("settings.scrobble.lastFmConnected", {user: app.settings.lastFmUsername || "Last.fm"}); color: Theme.accent; font.pixelSize: Theme.detailSize; Layout.fillWidth: true }
                            FlatButton { text: Theme.t("settings.scrobble.disconnect"); outlined: true; danger: true; onClicked: app.scrobbler.disconnectLastFm() }
                        }
                        Label {
                            objectName: "lastFmStatusLabel"
                            visible: !!app.scrobbler.lfmStatus
                            text: app.scrobbler.lfmStatus
                            color: app.scrobbler.lfmError ? Theme.danger : app.scrobbler.lfmBusy ? Theme.muted : Theme.accent
                            font.pixelSize: Theme.detailSize
                            wrapMode: Text.WordWrap
                            Layout.fillWidth: true
                        }
                    }
                    RowLayout {
                        Layout.fillWidth: true; spacing: 8; visible: app.scrobbler.queuedCount > 0
                        Label { text: Theme.t("settings.scrobble.queued", {count: app.scrobbler.queuedCount}); color: Theme.muted; font.pixelSize: Theme.detailSize; wrapMode: Text.WordWrap; Layout.fillWidth: true }
                        FlatButton { text: Theme.t("settings.scrobble.flush"); outlined: true; onClicked: app.scrobbler.flushQueue() }
                    }
                }
            }
        }
    }
    Component {
        id: category3
        ColumnLayout {
            id: storageSection
            spacing: Theme.pageGap
            property string pendingClearFolder: ""
            property int pendingClearCount: -1
            property string pendingClearError: ""
            function openClearFolder(path) {
                pendingClearFolder = path;
                const preview = app.previewClearMusicFolder(path);
                pendingClearCount = preview.ok ? (preview.count || 0) : -1;
                pendingClearError = preview.ok ? "" : (preview.message || "");
                clearFolderDialog.open();
            }
            property string clearStatus: ""
            property string repairStatus: ""
            Component.onDestruction: pane.modalActive = false
            Label {
                text: Theme.t("settings.category.library")
                color: Theme.text
                font.pixelSize: Theme.titleSize
                font.weight: Font.DemiBold
            }
            Rectangle {
                Layout.fillWidth: true
                implicitHeight: foldersCard.implicitHeight + Theme.cardPadding * 2
                radius: 10
                color: Theme.surface
                border.width: 1
                border.color: Theme.separator
                ColumnLayout {
                    id: foldersCard
                    anchors.fill: parent
                    anchors.margins: Theme.cardPadding
                    spacing: 8
                    Label {
                        text: Theme.t("settings.library.folders")
                        color: Theme.text
                        font.pixelSize: Theme.fs(15)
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
                            font.pixelSize: Theme.fs(12)
                            wrapMode: Text.WordWrap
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
                                    onClicked: storageSection.openClearFolder(modelData.path)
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
                        font.pixelSize: Theme.fs(12)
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
                            glyph: "refresh-cw"
                            outlined: true
                            enabled: !library.scanning
                            onClicked: library.rescan()
                        }
                    }
                }
            }
            Rectangle {
                Layout.fillWidth: true
                implicitHeight: downloadCard.implicitHeight + Theme.cardPadding * 2
                radius: 10
                color: Theme.surface
                border.width: 1
                border.color: Theme.separator
                ColumnLayout {
                    id: downloadCard
                    anchors.fill: parent
                    anchors.margins: Theme.cardPadding
                    spacing: 8
                    RowLayout {
                        Label { text: Theme.t("settings.library.downloadFolder"); color: Theme.text; font.pixelSize: Theme.fs(15); font.weight: Font.Medium }
                        HelpButton {
                            explanation: Theme.t("settings.library.downloadFolderDesc") + "\n" + (app.recovery.lastSaved > 0
                                ? Theme.t("settings.library.dbLastSaved", {date: Qt.formatDateTime(new Date(app.recovery.lastSaved), Qt.DefaultLocaleShortDate)})
                                : Theme.t("settings.library.dbNotSaved"))
                        }
                    }
                    Label {
                        text: app.settings.musicDir
                        color: Theme.muted
                        Layout.fillWidth: true
                        elide: Text.ElideMiddle
                        font.pixelSize: Theme.fs(12)
                    }
                    Label {
                        visible: !!app.recovery.status
                        text: app.recovery.status
                        color: Theme.muted
                        font.pixelSize: Theme.fs(12)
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
                            glyph: "save"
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
                            onClicked: storageSection.openClearFolder(app.settings.musicDir)
                        }
                    }
                    Label {
                        visible: !!storageSection.clearStatus
                        text: storageSection.clearStatus
                        color: Theme.muted
                        font.pixelSize: Theme.fs(12)
                        wrapMode: Text.WordWrap
                        Layout.fillWidth: true
                    }
                    Rectangle { Layout.fillWidth: true; implicitHeight: 1; color: Theme.separator }
                    AppCheck {
                        objectName: "useUploaderAsArtistToggle"
                        text: Theme.t("settings.library.useUploaderAsArtist")
                        help: Theme.t("settings.library.useUploaderAsArtistDesc")
                        checked: app.settings.useUploaderAsArtist !== false
                        onToggled: app.setSetting("useUploaderAsArtist", checked)
                    }
                    AppCheck {
                        objectName: "allowPlaylistDuplicates"
                        text: Theme.t("settings.library.allowDuplicates")
                        help: Theme.t("settings.library.allowDuplicatesDesc")
                        checked: !!app.settings.allowPlaylistDuplicates
                        onToggled: app.setSetting("allowPlaylistDuplicates", checked)
                    }
                }
            }
            Rectangle {
                Layout.fillWidth: true
                implicitHeight: toolsCard.implicitHeight + Theme.cardPadding * 2
                radius: 10
                color: Theme.surface
                border.width: 1
                border.color: Theme.separator
                ColumnLayout {
                    id: toolsCard
                    anchors.fill: parent
                    anchors.margins: Theme.cardPadding
                    spacing: 8
                    RowLayout {
                        FlatButton {
                            id: toolsToggle
                            text: Theme.t("settings.library.tools")
                            checkable: true
                            glyph: checked ? "chevron-up" : "chevron-down"
                        }
                        HelpButton { explanation: Theme.t("settings.library.toolsHelp") }
                    }
                    Flow {
                        visible: toolsToggle.checked
                        Layout.fillWidth: true
                        spacing: 10
                        FlatButton { text: Theme.t("settings.library.findMissing"); glyph: "folder-search"; outlined: true; enabled: !app.libraryTools.busy; onClicked: app.libraryTools.findMissing() }
                        FlatButton { text: Theme.t("settings.library.findDuplicates"); glyph: "files"; outlined: true; enabled: !app.libraryTools.busy; onClicked: app.libraryTools.findDuplicates() }
                        FlatButton {
                            text: Theme.t("settings.library.repairDownloads")
                            glyph: "wrench"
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
                        font.pixelSize: Theme.fs(12)
                        wrapMode: Text.WordWrap
                        Layout.fillWidth: true
                    }
                }
            }
            AppDialog {
                id: clearFolderDialog
                parent: Overlay.overlay
                anchors.centerIn: parent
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
                        visible: storageSection.pendingClearCount >= 0 || !!storageSection.pendingClearError
                        text: storageSection.pendingClearError
                              ? storageSection.pendingClearError
                              : Theme.t(storageSection.pendingClearCount === 1 ? "common.audioFiles.one" : "common.audioFiles.other",
                                        {count: storageSection.pendingClearCount})
                        color: storageSection.pendingClearError ? Theme.danger : Theme.text
                        font.weight: Font.Medium
                        wrapMode: Text.WordWrap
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
                        enabled: !storageSection.pendingClearError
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
            spacing: Theme.pageGap
            SyncSettings { Layout.fillWidth: true }
        }
    }
    Component {
        id: category5
        ColumnLayout {
            spacing: Theme.pageGap
            BackupSettings { Layout.fillWidth: true }
        }
    }
    Component {
        id: category6
        ColumnLayout {
            spacing: Theme.pageGap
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
            spacing: Theme.pageGap
            property string resetStatus: ""
            property string devHint: ""
            property string logStatus: ""
            property int logoTaps: 0
            property var diag: app.settings.developerMode ? app.diagnostics() : ({})
            function refreshDiagnostics() {
                if (app.settings.developerMode) diag = app.diagnostics();
            }
            Component.onDestruction: pane.modalActive = false
            Label {
                text: Theme.t("settings.category.about")
                color: Theme.text
                font.pixelSize: Theme.titleSize
                font.weight: Font.DemiBold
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
                        Item {
                            Layout.preferredWidth: 80
                            Layout.preferredHeight: 80
                            Image {
                                anchors.fill: parent
                                source: "qrc:/assets/brand/silly-cat.png"
                                sourceSize: Qt.size(Math.round(160 * Screen.devicePixelRatio), Math.round(160 * Screen.devicePixelRatio))
                                smooth: true
                                mipmap: false
                                fillMode: Image.PreserveAspectFit
                            }
                            MouseArea {
                                id: logoTapArea
                                objectName: "aboutLogoTrigger"
                                anchors.fill: parent
                                cursorShape: Qt.PointingHandCursor
                                onClicked: {
                                    if (!app.settings.developerModeUnlocked) {
                                        aboutSection.logoTaps += 1;
                                        if (aboutSection.logoTaps >= 3) {
                                            aboutSection.logoTaps = 0;
                                            app.setSettings({ developerModeUnlocked: true, developerMode: true });
                                            aboutSection.diag = app.diagnostics();
                                            aboutSection.devHint = Theme.t("settings.about.devUnlocked");
                                        }
                                    } else {
                                        const next = !app.settings.developerMode;
                                        app.setSetting("developerMode", next);
                                        if (next) aboutSection.diag = app.diagnostics();
                                        aboutSection.devHint = "";
                                    }
                                }
                            }
                        }
                        ColumnLayout {
                            Layout.fillWidth: true
                            spacing: 4
                            Label {
                                text: "SillyPlayer"
                                color: Theme.text
                                font.pixelSize: Theme.fs(18)
                                font.weight: Font.DemiBold
                            }
                            Label {
                                text: "Silly Cat Productions"
                                color: Theme.text
                                font.pixelSize: Theme.fs(13)
                            }
                            Label {
                                text: Theme.t("settings.about.version", {version: Qt.application.version})
                                color: Theme.muted
                                font.pixelSize: Theme.fs(12)
                            }
                        }
                    }
                    Label {
                        visible: aboutSection.devHint.length > 0
                        text: aboutSection.devHint
                        color: Theme.accent
                        font.pixelSize: Theme.fs(12)
                        wrapMode: Text.WordWrap
                        Layout.fillWidth: true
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
                        FlatButton {
                            text: Theme.t("settings.about.exit")
                            glyph: "x"
                            outlined: true
                            danger: true
                            onClicked: Qt.quit()
                        }
                    }
                    Rectangle { Layout.fillWidth: true; implicitHeight: 1; color: Theme.separator }
                    Label {
                        Layout.fillWidth: true
                        text: Theme.t("settings.about.logInfo")
                        color: Theme.muted
                        font.pixelSize: Theme.fs(12)
                        wrapMode: Text.WordWrap
                    }
                    FlatButton {
                        objectName: "exportLogButton"
                        text: Theme.t("settings.about.exportLog")
                        glyph: "download"
                        outlined: true
                        onClicked: aboutSection.logStatus = app.exportErrorLog()
                    }
                    Label {
                        visible: text.length > 0
                        text: aboutSection.logStatus
                        color: text === Theme.t("settings.about.logFailed") ? Theme.danger : Theme.muted
                        Layout.fillWidth: true
                        wrapMode: Text.WordWrap
                    }
                }
            }
            Rectangle {
                Layout.fillWidth: true
                implicitHeight: updateCard.implicitHeight + Theme.cardPadding * 2
                radius: 10
                color: Theme.surface
                border.width: 1
                border.color: Theme.separator
                ColumnLayout {
                    id: updateCard
                    anchors.fill: parent
                    anchors.margins: Theme.cardPadding
                    spacing: 8
                    Label {
                        text: Theme.t("update.title")
                        color: Theme.text
                        font.pixelSize: Theme.fs(15)
                        font.weight: Font.Medium
                    }
                    AppCheck {
                        text: Theme.t("update.notify")
                        help: Theme.t("update.desc")
                        checked: app.settings.updateNotifications !== false
                        onToggled: app.setSetting("updateNotifications", checked)
                    }
                    RowLayout {
                        Layout.fillWidth: true
                        spacing: 10
                        FlatButton {
                            text: app.updateInfo.checking ? Theme.t("update.checking") : Theme.t("update.check")
                            glyph: "refresh-cw"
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
                        font.pixelSize: Theme.fs(12)
                        wrapMode: Text.WordWrap
                        Layout.fillWidth: true
                    }
                }
            }
            Rectangle {
                objectName: "developerToolsCard"
                visible: !!app.settings.developerMode
                Layout.fillWidth: true
                implicitHeight: devCard.implicitHeight + Theme.cardPadding * 2
                radius: 10
                color: Theme.surface
                border.width: 1
                border.color: Theme.separator
                ColumnLayout {
                    id: devCard
                    anchors.fill: parent
                    anchors.margins: Theme.cardPadding
                    spacing: 10
                    RowLayout {
                        Layout.fillWidth: true
                        Label {
                            text: Theme.t("settings.about.devTools")
                            color: Theme.text
                            font.pixelSize: Theme.fs(15)
                            font.weight: Font.Medium
                            Layout.fillWidth: true
                        }
                        FlatButton {
                            glyph: "refresh-cw"
                            hint: Theme.t("common.refresh")
                            onClicked: aboutSection.refreshDiagnostics()
                        }
                    }
                    Rectangle {
                        Layout.fillWidth: true
                        implicitHeight: diagCol.implicitHeight + 20
                        radius: 8
                        color: Qt.alpha(Theme.hover, 0.35)
                        ColumnLayout {
                            id: diagCol
                            anchors.fill: parent
                            anchors.margins: 10
                            spacing: 4
                            Label { text: Theme.t("settings.about.devDiagnostics"); color: Theme.text; font.pixelSize: Theme.fs(12); font.weight: Font.Medium }
                            Label { text: (aboutSection.diag.os || "") + " · Qt " + (aboutSection.diag.qt || "") + " · " + (aboutSection.diag.graphics || ""); color: Theme.muted; font.pixelSize: Theme.fs(11); wrapMode: Text.WordWrap; Layout.fillWidth: true }
                            Label { text: "RAM: " + (aboutSection.diag.memory || "-"); color: Theme.muted; font.pixelSize: Theme.fs(11); wrapMode: Text.WordWrap; Layout.fillWidth: true }
                            Label { text: "Library: " + (aboutSection.diag.library || "-"); color: Theme.muted; font.pixelSize: Theme.fs(11); wrapMode: Text.WordWrap; Layout.fillWidth: true }
                            Label { text: "Audio: " + (aboutSection.diag.audio || "-"); color: Theme.muted; font.pixelSize: Theme.fs(11); wrapMode: Text.WordWrap; Layout.fillWidth: true }
                            Label { text: "Sync: " + (aboutSection.diag.sync || "-"); color: Theme.muted; font.pixelSize: Theme.fs(11); wrapMode: Text.WordWrap; Layout.fillWidth: true }
                            Label { visible: !!(aboutSection.diag.scanDetail); text: aboutSection.diag.scanDetail || ""; color: Theme.muted; font.pixelSize: Theme.fs(11); wrapMode: Text.WordWrap; Layout.fillWidth: true }
                        }
                    }
                    Flow {
                        Layout.fillWidth: true
                        spacing: 8
                        FlatButton {
                            objectName: "copyDiagnosticsButton"
                            text: Theme.t("settings.about.copyDiagnostics")
                            glyph: "copy"
                            outlined: true
                            onClicked: {
                                if (app.copyDiagnostics()) aboutSection.resetStatus = Theme.t("settings.about.diagnosticsCopied");
                            }
                        }
                        FlatButton {
                            text: Theme.t("settings.about.trimMemory")
                            glyph: "sparkles"
                            outlined: true
                            onClicked: {
                                app.trimMemory(true);
                                aboutSection.refreshDiagnostics();
                            }
                        }
                        FlatButton {
                            text: Theme.t("settings.about.openDataFolder")
                            glyph: "folder"
                            outlined: true
                            onClicked: app.openDataFolder()
                        }
                        FlatButton {
                            text: Theme.t("settings.about.openCacheFolder")
                            glyph: "folder"
                            outlined: true
                            onClicked: app.openCacheFolder()
                        }
                    }
                    Rectangle { Layout.fillWidth: true; implicitHeight: 1; color: Theme.separator }
                    Label {
                        text: Theme.t("settings.about.resetDesktopDesc")
                        color: Theme.muted
                        font.pixelSize: Theme.fs(12)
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
                        font.pixelSize: Theme.fs(12)
                        wrapMode: Text.WordWrap
                        Layout.fillWidth: true
                    }
                }
            }
            AppDialog {
                id: resetLibraryDialog
                objectName: "resetDesktopLibraryDialog"
                parent: Overlay.overlay
                anchors.centerIn: parent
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
                        font.pixelSize: Theme.fs(12)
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
