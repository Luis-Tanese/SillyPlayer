import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

FocusScope {
    id: bar
    required property var shell
    readonly property bool compactVolume: bar.width <= 780
    readonly property bool volumePopupOpen: volumePopup.opened
    function closeVolumePopup() { volumePopup.close(); }
    property real lastVolume: music.volume > 0 ? music.volume : 70
    onCompactVolumeChanged: if (!compactVolume && volumePopup.opened) volumePopup.close()
    Connections {
        target: music
        function onVolumeChanged() {
            if (music.volume > 0) bar.lastVolume = music.volume;
        }
    }
    function toggleMute() {
        music.volume = music.volume > 0 ? 0 : Math.max(1, bar.lastVolume);
    }
    function stepVolume(deltaY) {
        if (!deltaY) return;
        const step = deltaY > 0 ? 5 : -5;
        // bottom bar stays capped at 100 unless boosted higher in the expanded player
        const cap = Math.max(100, music.volume);
        music.volume = Math.max(0, Math.min(cap, Math.round(music.volume + step)));
    }
    implicitHeight: Math.max(72, Math.round(72 * Math.max(0.95, Theme.fontScale)))
    Rectangle {
        anchors.fill: parent
        color: Theme.base
        radius: bar.shell ? bar.shell.cornerRadius : 0
        // keep top corners square while letting bottom corners follow the rounded window frame (qt 6.4 has no per-corner radius)
        Rectangle {
            visible: bar.shell && bar.shell.cornerRadius > 0
            anchors.top: parent.top
            width: parent.width
            height: Math.min(parent.height / 2, bar.shell.cornerRadius)
            color: Theme.base
        }
        Rectangle {
            width: parent.width
            height: 1
            color: Theme.separator
        }
    }
    SeekBar {
        anchors.top: parent.top
        anchors.topMargin: -8
        width: parent.width
        backend: music
        thin: true
        z: 2
    }
    RowLayout {
        anchors.fill: parent
        anchors.topMargin: 8
        anchors.bottomMargin: 6
        anchors.leftMargin: Theme.pageMargin(bar.width)
        anchors.rightMargin: Theme.pageMargin(bar.width)
        spacing: bar.width > 800 ? 24 : 10
        RowLayout {
            Layout.fillWidth: true
            Layout.preferredWidth: bar.width * 0.30
            Layout.minimumWidth: 155
            spacing: 12
            Art {
                source: app.current.art || ""
                implicitWidth: Theme.coverSize
                implicitHeight: Theme.coverSize
                interactive: !!app.current.id
                onClicked: shell.expand()
            }
            ColumnLayout {
                Layout.fillWidth: true
                Layout.minimumWidth: 70
                spacing: 2
                RowLayout {
                    Layout.fillWidth: true
                    spacing: 6
                    Label {
                        Layout.fillWidth: true
                        text: app.current.title || Theme.t("player.chooseSong")
                        color: Theme.text
                        elide: Text.ElideRight
                        font.pixelSize: Theme.fs(13)
                        font.weight: Font.Medium
                    }
                    Label {
                        objectName: "compactSpeedBadge"
                        text: app.modifierLabel(app.current)
                        visible: !!text
                        Layout.maximumWidth: 100
                        elide: Text.ElideRight
                        color: Theme.accent; font.pixelSize: Theme.fs(10)
                        ToolTip.visible: speedHover.hovered
                        ToolTip.text: text
                        HoverHandler { id: speedHover }
                    }
                }
                Label {
                    Layout.fillWidth: true
                    visible: !!app.current.id || !!music.error || (youtubePlayer.loaded && !youtubePlayer.paused)
                    text: music.error ? Theme.t("player.error", {error: music.error}) : youtubePlayer.loaded && !youtubePlayer.paused ? Theme.t("player.pausedForBrowse", {provider: online.providerName}) : (app.current.artist || Theme.t("player.localLibrary"))
                    color: music.error ? Theme.danger : Theme.muted
                    elide: Text.ElideRight
                    font.pixelSize: Theme.detailSize
                }
                Label {
                    objectName: "playlistContext"
                    Layout.fillWidth: true
                    visible: app.sourceContext.kind === "playlist"
                    text: Theme.t("player.from", {name: app.sourceContext.name || ""})
                    color: Theme.muted; font.pixelSize: Theme.fs(10); elide: Text.ElideRight
                    ToolTip.visible: contextHover.hovered
                    ToolTip.text: text
                    HoverHandler { id: contextHover }
                }
            }
        }
        RowLayout {
            spacing: 3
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
                primary: true
                implicitWidth: Math.max(42, Theme.controlHeight + 6)
                implicitHeight: Math.max(42, Theme.controlHeight + 6)
                onClicked: app.toggle()
            }
            FlatButton {
                enabled: !!app.current.id
                glyph: "skip-forward"
                hint: Theme.t("player.next")
                onClicked: app.next()
            }
            FlatButton {
                enabled: !!app.current.id
                glyph: app.currentLiked ? "heart-filled" : "heart"
                hint: app.currentLiked ? Theme.t("player.likeRemove") : Theme.t("player.likeAdd")
                checked: app.currentLiked
                onClicked: app.like(app.current.id)
            }
            FlatButton {
                objectName: "openLyrics"
                glyph: "mic-vocal"
                hint: Theme.t("player.lyrics.title")
                enabled: !!app.current.id
                onClicked: shell.expand(true)
            }
            FlatButton {
                glyph: "list-music"
                hint: Theme.t("player.queue")
                onClicked: shell.toggleQueue()
            }
        }
        RowLayout {
            Layout.fillWidth: true
            Layout.preferredWidth: bar.width * 0.30
            Layout.minimumWidth: bar.width > 780 ? 144 : 36
            spacing: 5
            Item {
                Layout.fillWidth: true
            }
            Label {
                visible: bar.width > 1020 && !!app.current.id
                text: visible ? (app.time(music.positionSeconds) + " / " + (music.duration > 0 ? app.time(music.duration) : "–:––")) : ""
                color: Theme.muted
                font.pixelSize: Theme.fs(10)
                Layout.rightMargin: 8
            }
            FlatButton {
                visible: app.sleepTimer.active
                text: app.time(app.sleepTimer.remainingSeconds)
                glyph: "clock"
                hint: Theme.t("player.sleepTimer")
                onClicked: shell.showSleepTimer()
            }
            FlatButton {
                id: volumeButton
                objectName: "musicVolumeButton"
                glyph: music.volume > 0 ? "volume-2" : "volume-x"
                hint: bar.compactVolume ? Theme.t("player.volume") + " (" + Math.round(music.volume) + "%)" : Theme.t("player.mute")
                checked: volumePopup.visible
                onClicked: {
                    if (bar.compactVolume) {
                        // same jack-in-the-box guard as AppMenu so a second click closes the volume popover cleanly
                        if (volumePopup.opened || (Date.now() - volumePopup.closedAtMs) < 250) volumePopup.close();
                        else volumePopup.open();
                    } else {
                        bar.toggleMute();
                    }
                }
                WheelHandler {
                    onWheel: event => {
                        bar.stepVolume(event.angleDelta.y);
                        event.accepted = true;
                    }
                }
                Popup {
                    id: volumePopup
                    objectName: "compactVolumePopup"
                    property double closedAtMs: 0
                    onClosed: closedAtMs = Date.now()
                    parent: volumeButton
                    x: volumeButton.width - width
                    y: -height - 8
                    padding: 10
                    margins: 8
                    closePolicy: Popup.CloseOnEscape | Popup.CloseOnPressOutsideParent
                    background: Rectangle {
                        radius: Theme.controlRadius
                        color: Theme.base
                        border.color: Theme.rail
                    }
                    contentItem: RowLayout {
                        spacing: 8
                        FlatButton {
                            objectName: "compactVolumeMute"
                            glyph: music.volume > 0 ? "volume-2" : "volume-x"
                            hint: Theme.t("player.mute")
                            onClicked: bar.toggleMute()
                        }
                        VolumeSlider {
                            id: compactVolumeSlider
                            objectName: "compactMusicVolume"
                            Layout.preferredWidth: 132
                            backend: music
                            Accessible.name: Theme.t("player.volume")
                        }
                        Label {
                            text: Math.round(music.volume) + "%"
                            color: music.volume > 100 ? Theme.accent : Theme.muted
                            font.pixelSize: Theme.fs(11)
                            horizontalAlignment: Text.AlignRight
                            Layout.preferredWidth: Math.max(38, Math.round(38 * Math.max(1.0, Theme.fontScale)))
                        }
                    }
                }
            }
            Item {
                Layout.preferredWidth: bar.compactVolume ? 0 : 98
                implicitHeight: volume.implicitHeight
                VolumeSlider {
                    id: volume
                    objectName: "musicVolume"
                    visible: parent.width > 0
                    anchors.fill: parent
                    backend: music
                    Accessible.name: Theme.t("player.volume")
                }
                WheelHandler {
                    enabled: volume.visible
                    onWheel: event => {
                        bar.stepVolume(event.angleDelta.y);
                        event.accepted = true;
                    }
                }
            }
        }
    }
}
