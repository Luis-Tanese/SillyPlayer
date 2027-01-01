import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

Item {
    id: expandedView
    required property var musicPane
    required property var shell
    anchors.fill: parent
    anchors.margins: musicPane && musicPane.height < 550 ? 16 : 24
    readonly property bool wide: !!musicPane && musicPane.width >= 760
    readonly property bool swapArt: !!shell && shell.showLyrics && !wide
    readonly property bool lyricsVisible: panel.visible && !!panel.item
    readonly property bool lyricsModal: !!panel.item && panel.item.modalActive
    RowLayout {
        id: header
        anchors.left: parent.left
        anchors.right: parent.right
        anchors.top: parent.top
        FlatButton {
            glyph: "arrow-left"
            hint: Theme.t("common.back")
            onClicked: if (expandedView.shell) expandedView.shell.collapse()
        }
        Item {
            Layout.fillWidth: true
        }
        FlatButton {
            objectName: "toggleLyrics"
            glyph: "mic-vocal"
            hint: Theme.t("player.lyrics.title")
            checked: expandedView.shell.showLyrics
            onClicked: expandedView.shell.showLyrics = !checked
        }
        FlatButton {
            glyph: "list-music"
            hint: Theme.t("player.queue")
            onClicked: if (expandedView.shell) expandedView.shell.toggleQueue()
        }
        FlatButton {
            glyph: "ellipsis"
            hint: Theme.t("player.options")
            onClicked: if (expandedView.shell) expandedView.shell.playerMenu(this)
        }
    }
    Loader {
        id: panel
        active: !!expandedView.shell && expandedView.shell.showLyrics
        visible: active
        anchors.top: header.bottom
        anchors.topMargin: 8
        anchors.right: parent.right
        width: expandedView.wide ? parent.width * 0.51 : parent.width
        height: Math.max(0, parent.height - y - (expandedView.swapArt ? controls.implicitHeight + 8 : 0))
        source: "LyricsView.qml"
    }
    ColumnLayout {
        id: controls
        spacing: expandedView.musicPane && expandedView.musicPane.height < 550 ? 4 : 8
        anchors.left: parent.left
        anchors.bottom: parent.bottom
        width: expandedView.wide && panel.active ? parent.width - panel.width - 24 : parent.width
        height: expandedView.swapArt ? implicitHeight : parent.height - header.height
        Item {
            visible: !expandedView.swapArt
            Layout.fillHeight: true
            Layout.minimumHeight: 0
        }
        Item {
            visible: !expandedView.swapArt
            Layout.alignment: Qt.AlignHCenter
            Layout.preferredWidth: expandedView.musicPane ? Math.max(72, Math.min(controls.width - 28, expandedView.musicPane.height - Math.round(390 * Math.max(1.0, Theme.fontScale)), 360)) : 240
            Layout.preferredHeight: Layout.preferredWidth
            Art { anchors.fill: parent; source: app.current.art || "" }
        }
        Item {
            visible: !expandedView.swapArt
            implicitHeight: 10
        }
        Label {
            Layout.fillWidth: true
            text: app.current.title || Theme.t("player.chooseSong")
            horizontalAlignment: Text.AlignHCenter
            font.pixelSize: Theme.fs(expandedView.musicPane && expandedView.musicPane.width > 700 ? 24 : 19)
            color: Theme.text
            elide: Text.ElideRight
        }
        Label {
            Layout.fillWidth: true
            elide: Text.ElideRight
            text: app.current.artist || ""
            horizontalAlignment: Text.AlignHCenter
            color: Theme.muted
            font.pixelSize: Theme.fs(14)
        }
        Label {
            objectName: "expandedSpeedBadge"
            Layout.alignment: Qt.AlignHCenter
            text: app.modifierLabel(app.current)
            visible: !!text
            color: Theme.accent; font.pixelSize: Theme.fs(11)
        }
        ColumnLayout {
            Layout.alignment: Qt.AlignHCenter
            Layout.preferredWidth: expandedView.musicPane ? Math.min(540, controls.width) : 480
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
                    font.pixelSize: Theme.fs(11)
                }
                Item {
                    Layout.fillWidth: true
                }
                Label {
                    text: music.duration > 0 ? app.time(music.duration) : Theme.t("common.unknownDuration")
                    color: Theme.muted
                    font.pixelSize: Theme.fs(11)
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
                enabled: !!app.current.id
                glyph: app.currentLiked ? "heart-filled" : "heart"
                hint: app.currentLiked ? Theme.t("player.likeRemove") : Theme.t("player.likeAdd")
                checked: app.currentLiked
                onClicked: app.like(app.current.id)
            }
        }
        RowLayout {
            id: expandedVolumeRow
            visible: !expandedView.swapArt || expandedView.height > 530
            Layout.alignment: Qt.AlignHCenter
            spacing: 8
            property real lastVolume: music.volume > 0 ? music.volume : 70
            Connections {
                target: music
                function onVolumeChanged() {
                    if (music.volume > 0) expandedVolumeRow.lastVolume = music.volume;
                }
            }
            FlatButton {
                glyph: music.volume > 0 ? "volume-2" : "volume-x"
                hint: Theme.t("player.mute")
                onClicked: music.volume = music.volume > 0 ? 0 : Math.max(1, expandedVolumeRow.lastVolume)
            }
            Item {
                Layout.preferredWidth: expandedView.musicPane ? Math.max(120, Math.min(220, expandedView.musicPane.width - 170)) : 180
                implicitHeight: expandedVolumeSlider.implicitHeight
                VolumeSlider {
                    id: expandedVolumeSlider
                    objectName: "expandedVolume"
                    anchors.fill: parent
                    to: 300
                    backend: music
                    Accessible.name: Theme.t("player.volume")
                }
                WheelHandler {
                    onWheel: event => {
                        if (!event.angleDelta.y) return;
                        const step = event.angleDelta.y > 0 ? 5 : -5;
                        music.volume = Math.max(0, Math.min(300, Math.round(music.volume + step)));
                        event.accepted = true;
                    }
                }
            }
            Label {
                objectName: "expandedVolumeLabel"
                text: Math.round(music.volume) + "%"
                color: music.volume > 100 ? Theme.accent : Theme.muted
                font.pixelSize: Theme.fs(11)
                horizontalAlignment: Text.AlignRight
                Layout.preferredWidth: 38
            }
        }
        Label {
            Layout.alignment: Qt.AlignHCenter
            text: music.error
            visible: !!text
            color: Theme.danger
            wrapMode: Text.Wrap
            Layout.maximumWidth: expandedView.musicPane ? controls.width : 480
        }
        Item {
            visible: !expandedView.swapArt
            Layout.fillHeight: true
            Layout.minimumHeight: 0
        }
    }
}
