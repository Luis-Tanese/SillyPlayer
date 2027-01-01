import QtQuick
import QtQuick.Controls
import QtQuick.Layouts
import SillyPlayer 1.0

ColumnLayout {
    id: content
    required property var drawer
    spacing: 6
    RowLayout {
        Layout.fillWidth: true
        Label {
            text: Theme.t("player.queue")
            elide: Text.ElideRight
            color: Theme.text
            font.pixelSize: Theme.fs(19)
            Layout.fillWidth: true
        }
        FlatButton {
            Layout.minimumWidth: Theme.controlHeight
            glyph: "x"
            hint: Theme.t("player.closeQueue")
            onClicked: if (content.drawer) content.drawer.close()
        }
    }
    RowLayout {
        Label {
            textFormat: Text.PlainText
            text: app.context
            color: Theme.muted
            Layout.fillWidth: true
            elide: Text.ElideRight
        }
        FlatButton {
            text: Theme.t("player.clearUpcoming")
            glyph: "list-x"
            enabled: app.hasUpcoming
            onClicked: app.clearUpcoming()
        }
    }
    ListView {
        id: queueList
        Layout.fillWidth: true
        Layout.fillHeight: true
        Component.onCompleted: Theme.tuneScroll(this)
        model: StableListModel {
            id: playbackQueueModel
            rows: content.drawer && content.drawer.visible ? app.queue : []
        }
        Connections { target: library; function onTracksUpdated(patches) { playbackQueueModel.patchTracks(patches); } }
        clip: true
        ScrollBar.vertical: ScrollBar {
        }
        delegate: Rectangle {
            required property var record
            property var modelData: record
            required property int index
            width: queueList.width - 6
            height: Theme.rowHeight
            color: modelData.isCurrent ? Theme.hover : "transparent"
            RowLayout {
                anchors.fill: parent
                spacing: 8
                FlatButton {
                    id: dragGrip
                    objectName: "queueGrip-" + index
                    Layout.minimumWidth: Theme.controlHeight
                    glyph: "grip-vertical"
                    hint: Theme.t("common.dragToReorder")
                    property string originEntryId: ""
                    DragHandler {
                        id: reorder
                        target: null
                        onActiveChanged: {
                            if (active)
                                dragGrip.originEntryId = modelData.entryId || "";
                            else if (dragGrip.originEntryId && content.drawer && content.drawer.visible) {
                                const rows = app.queue || [];
                                const from = rows.findIndex(r => r && r.entryId === dragGrip.originEntryId);
                                if (from >= 0 && rows.length > 0)
                                    app.moveQueue(from, Math.max(0, Math.min(rows.length - 1, from + Math.round(translation.y / Theme.rowHeight))));
                                dragGrip.originEntryId = "";
                            } else {
                                dragGrip.originEntryId = "";
                            }
                        }
                    }
                }
                Art {
                    source: modelData.art || ""
                    implicitWidth: Theme.coverSize
                    implicitHeight: Theme.coverSize
                }
                FlatButton {
                    Layout.fillWidth: true
                    Layout.minimumWidth: 0
                    implicitHeight: Theme.rowHeight
                    leftPadding: 0; rightPadding: 0
                    onClicked: app.queuePlay(modelData.entryId)
                    contentItem: Column {
                        spacing: 3
                        Label {
                            width: parent.width
                            textFormat: Text.PlainText
                            text: (modelData.isCurrent ? Theme.t("player.playingPrefix") : "") + modelData.title
                            elide: Text.ElideRight
                            color: modelData.isCurrent ? Theme.accent : Theme.text
                            font.pixelSize: Theme.bodySize
                        }
                        Label {
                            width: parent.width
                            textFormat: Text.PlainText
                            text: modelData.artist || Theme.t("common.unknownArtist")
                            elide: Text.ElideRight
                            color: Theme.muted
                            font.pixelSize: Theme.detailSize
                        }
                    }
                }
                FlatButton {
                    Layout.minimumWidth: Theme.controlHeight
                    glyph: "x"
                    hint: Theme.t("player.removeFromQueue")
                    enabled: !modelData.isCurrent
                    onClicked: app.removeQueue(modelData.entryId)
                }
            }
        }
    }
}
