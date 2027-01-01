import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

ItemDelegate {
    id: row
    property string title: ""
    property string subtitle: ""
    property string cover: ""
    property string glyph: ""
    property bool pinned: false
    property bool actions: false
    property bool selectable: false
    property bool selected: false
    signal menuRequested(var anchor)
    implicitHeight: Theme.rowHeight
    padding: 8
    background: Rectangle { radius: Theme.controlRadius; border.width: row.activeFocus ? 1 : 0; border.color: Theme.accent; color: row.selected ? Qt.alpha(Theme.accent, 0.12) : row.hovered ? Qt.alpha(Theme.hover, 0.5) : "transparent" }
    contentItem: RowLayout {
        spacing: row.width < 400 ? 8 : 12
        AppCheck {
            Layout.preferredWidth: 26
            visible: row.selectable; modelDriven: true; checked: row.selected
            onClicked: row.clicked()
            Accessible.name: "Select " + row.title
        }
        Item {
            Layout.preferredWidth: Theme.coverSize
            Layout.preferredHeight: Theme.coverSize
            Art { anchors.fill: parent; source: row.cover; visible: !!row.cover || !row.glyph }
            Rectangle {
                anchors.fill: parent
                visible: !!row.glyph && !row.cover
                radius: Theme.controlRadius
                color: Theme.surface
                border.width: 1
                border.color: Theme.separator
                AppIcon { anchors.centerIn: parent; width: 20; height: 20; glyph: row.glyph; color: Theme.accent }
            }
        }
        ColumnLayout {
            Layout.fillWidth: true
            spacing: 2
            RowLayout {
                Layout.fillWidth: true
                spacing: 6
                Label { objectName: "collectionTitle"; text: row.title; textFormat: Text.PlainText; color: Theme.text; elide: Text.ElideRight; Layout.fillWidth: true; font.pixelSize: Theme.bodySize }
                AppIcon {
                    visible: row.pinned
                    glyph: "pin"
                    width: 14
                    height: 14
                    color: Theme.accent
                }
            }
            Label { text: row.subtitle; textFormat: Text.PlainText; visible: !!text; color: Theme.muted; elide: Text.ElideRight; Layout.fillWidth: true; font.pixelSize: Theme.detailSize }
        }
        FlatButton { glyph: "ellipsis"; icon.color: Theme.muted; hint: Theme.t("music.collectionActions"); visible: row.actions; onClicked: row.menuRequested(this) }
    }
}
