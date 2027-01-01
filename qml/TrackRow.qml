import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

Rectangle {
    id: row
    required property var track
    required property var shell
    objectName: "songRow"
    property var selectionController: null
    property bool selected: false
    property string statistic: ""
    property var sourceTracks: []
    property string sourceId: ""
    property string sourceName: "Songs"
    implicitHeight: Theme.rowHeight
    radius: Theme.controlRadius
    color: selected ? Qt.alpha(Theme.accent, 0.12) : hover.hovered ? Qt.alpha(Theme.hover, 0.5) : track.id === app.currentTrackId ? Qt.alpha(Theme.accent, 0.055) : "transparent"
    function activate(modifiers, artwork) {
        if (selectionController && selectionController.rowClick(track, modifiers)) return;
        // send lightweight ids/memberIds instead of marshaling full track maps across JS->C++
        const refs = sourceTracks.map(t => typeof t === "string" ? t : (t.memberId ? { id: t.id, memberId: t.memberId } : t.id));
        app.playTrack(track.id, refs, sourceName, sourceId, track.memberId || "");
        if (artwork) shell.expand();
    }
    HoverHandler {
        id: hover
    }
    // desktop sticks to click plus shift/ctrl selection instead of drag-select
    MouseArea {
        id: rowMouse
        anchors.fill: parent
        onClicked: mouse => row.activate(mouse.modifiers, false)
    }
    RowLayout {
        anchors.fill: parent
        anchors.leftMargin: 8
        anchors.rightMargin: 8
        spacing: row.width < 400 ? 8 : 12
        AppCheck {
            objectName: "songSelectionCheck"
            visible: !!row.selectionController && row.selectionController.selectionMode
            modelDriven: true
            checked: row.selected
            Layout.preferredWidth: 26
            Accessible.name: "Select " + (row.track.title || "song")
            onClicked: row.selectionController.rowClick(row.track, 0)
        }
        Art {
            objectName: "trackArt"
            source: track.art || ""
            implicitWidth: Theme.coverSize
            implicitHeight: implicitWidth
            interactive: true
            actionGlyph: row.selectionController && row.selectionController.selectionMode ? "check" : "play"
            onClicked: modifiers => row.activate(modifiers, true)
        }
        ColumnLayout {
            Layout.fillWidth: true
            spacing: 2
            Label {
                text: track.title || Theme.t("common.unknownTitle")
                color: track.id === app.currentTrackId ? Theme.accent : Theme.text
                font.pixelSize: Theme.bodySize
                elide: Text.ElideRight
                Layout.fillWidth: true
            }
            Label {
                text: (track.artist || Theme.t("common.unknownArtist")) + (track.available ? "" : " · " + Theme.t("common.unavailable"))
                color: Theme.muted
                font.pixelSize: Theme.detailSize
                elide: Text.ElideRight
                Layout.fillWidth: true
            }
        }
        Label {
            objectName: "trackSpeedBadge"
            text: app.modifierLabel(row.track)
            visible: !!text
            Layout.maximumWidth: row.width < 420 ? 60 : 125
            color: Theme.accent; font.pixelSize: Theme.fs(10); elide: Text.ElideRight
            ToolTip.visible: badgeHover.hovered
            ToolTip.text: text
            HoverHandler { id: badgeHover }
        }
        Label {
            text: row.statistic
            visible: !!text
            color: Theme.muted
            font.pixelSize: Theme.fs(11)
        }
        Label {
            text: app.time(track.duration)
            color: Theme.muted
            font.pixelSize: Theme.detailSize
        }
        FlatButton {
            glyph: "ellipsis"
            icon.color: Theme.muted
            hint: Theme.t("player.songActions")
            onClicked: shell.trackMenu(track, this)
        }
    }
}
