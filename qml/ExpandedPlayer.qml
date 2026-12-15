import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

ColumnLayout {
    id: expandedView
    required property var musicPane
    required property var shell
    anchors.fill: parent
    anchors.margins: musicPane && musicPane.height < 550 ? 16 : 24
    spacing: musicPane && musicPane.height < 550 ? 4 : 8
    RowLayout {
        Layout.fillWidth: true
        FlatButton {
            glyph: "arrow-left"
            hint: Theme.t("common.back")
            onClicked: if (expandedView.shell) expandedView.shell.collapse()
        }
        Item {
            Layout.fillWidth: true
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
    Item {
        Layout.fillHeight: true
        Layout.minimumHeight: 0
    }
    Item {
        Layout.alignment: Qt.AlignHCenter
        Layout.preferredWidth: expandedView.musicPane ? Math.max(72, Math.min(expandedView.musicPane.width - 100, expandedView.musicPane.height - 390, 360)) : 240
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
        font.pixelSize: expandedView.musicPane && expandedView.musicPane.width > 700 ? 24 : 19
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
        Layout.preferredWidth: expandedView.musicPane ? Math.min(540, expandedView.musicPane.width - 60) : 480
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
            glyph: app.currentLiked ? "heart-filled" : "heart"
            hint: app.currentLiked ? Theme.t("player.likeRemove") : Theme.t("player.likeAdd")
            checked: app.currentLiked
            onClicked: app.like(app.current.id)
        }
    }
    RowLayout {
        id: expandedVolumeRow
        Layout.alignment: Qt.AlignHCenter
        spacing: 8
        property real lastVolume: 70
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
        VolumeSlider {
            objectName: "expandedVolume"
            Layout.preferredWidth: expandedView.musicPane ? Math.min(180, expandedView.musicPane.width - 130) : 160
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
        Layout.maximumWidth: expandedView.musicPane ? expandedView.musicPane.width - 50 : 480
    }
    Item {
        Layout.fillHeight: true
        Layout.minimumHeight: 0
    }
}
