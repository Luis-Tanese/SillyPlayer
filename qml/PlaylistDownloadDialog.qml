import QtQuick
import QtQuick.Controls
import QtQuick.Layouts
import SillyPlayer 1.0

AppDialog {
    id: dialog
    parent: Overlay.overlay
    anchors.centerIn: parent
    width: Math.min(parent.width - 40, 720)
    height: Math.min(parent.height - 40, 690)
    title: online.playlist.title || Theme.t("browse.playlist.title")
    standardButtons: Dialog.NoButton
    property bool createLocal: false
    onClosed: online.playlist.dismiss()
    function openWithState() {
        link.text = online.playlist.url;
        destination.text = app.settings.musicDir;
        again.checked = false;
        dialog.createLocal = false;
        localName.text = online.playlist.title || Theme.t("browse.playlist.defaultName");
        dialog.open();
    }
    Connections {
        target: online.playlist
        function onOpened() { dialog.openWithState(); }
    }
    ColumnLayout {
        anchors.fill: parent
        spacing: 10
        Item {
            Layout.fillWidth: true
            Layout.fillHeight: true
            ScrollView {
                id: form
                anchors.fill: parent
                contentWidth: availableWidth
                clip: true
                ScrollBar.horizontal.policy: ScrollBar.AlwaysOff
                ScrollBar.vertical: ScrollBar {
                    id: formBar
                    parent: form
                    anchors.top: form.top
                    anchors.right: form.right
                    anchors.bottom: form.bottom
                    policy: form.contentHeight > form.height + 2 ? ScrollBar.AlwaysOn : ScrollBar.AlwaysOff
                    implicitWidth: 8
                    contentItem: Rectangle {
                        implicitWidth: 6
                        radius: 3
                        color: formBar.pressed ? Theme.accent : Qt.alpha(Theme.muted, 0.55)
                    }
                    background: Rectangle {
                        radius: 3
                        color: Qt.alpha(Theme.rail, 0.45)
                    }
                }
                ColumnLayout {
                    width: form.availableWidth - (formBar.visible ? 14 : 0)
                    spacing: 10
                    RowLayout {
                        Layout.fillWidth: true
                        AppField {
                            id: link
                            objectName: "playlistDownloadUrl"
                            Layout.fillWidth: true
                            placeholderText: Theme.t("browse.playlist.urlPlaceholder")
                            onAccepted: online.playlist.load(text)
                        }
                        FlatButton { text: Theme.t("common.load"); enabled: !online.playlist.loading && !!link.text.trim(); onClicked: online.playlist.load(link.text) }
                    }
                    Label {
                        Layout.fillWidth: true
                        text: online.playlist.mix ? Theme.t("browse.playlist.mixHint") : Theme.t("browse.playlist.batchHint")
                        color: Theme.muted
                        wrapMode: Text.WordWrap
                    }
                    RowLayout {
                        Layout.fillWidth: true
                        Label { text: Theme.t("browse.playlist.counts", {selected: online.playlist.selectedCount, loaded: online.playlist.entries.length}); color: Theme.text; Layout.fillWidth: true }
                        FlatButton {
                            objectName: "playlistSelectAll"
                            text: online.playlist.allSelected ? Theme.t("common.deselectAll") : Theme.t("common.selectAll")
                            enabled: online.playlist.entries.length > 0
                            onClicked: online.playlist.toggleAll()
                        }
                    }
                    Rectangle {
                        Layout.fillWidth: true
                        Layout.preferredHeight: Math.max(150, Math.min(280, dialog.availableHeight - 360))
                        radius: 8
                        color: Qt.alpha(Theme.base, 0.55)
                        border.width: 1
                        border.color: Theme.separator
                        clip: true
                        ListView {
                            id: list
                            objectName: "playlistDownloadEntries"
                            anchors.fill: parent
                            anchors.margins: 4
                            anchors.rightMargin: listBar.visible ? 12 : 4
                            clip: true
                            spacing: 3
                            model: StableListModel { rows: online.playlist.entries }
                            ScrollBar.vertical: ScrollBar {
                                id: listBar
                                parent: list.parent
                                anchors.top: parent.top
                                anchors.right: parent.right
                                anchors.bottom: parent.bottom
                                anchors.margins: 3
                                policy: list.contentHeight > list.height + 2 ? ScrollBar.AlwaysOn : ScrollBar.AlwaysOff
                                implicitWidth: 7
                                contentItem: Rectangle {
                                    implicitWidth: 5
                                    radius: 3
                                    color: listBar.pressed ? Theme.accent : Qt.alpha(Theme.muted, 0.55)
                                }
                                background: Rectangle {
                                    radius: 3
                                    color: Qt.alpha(Theme.rail, 0.4)
                                }
                            }
                            delegate: Rectangle {
                                id: row
                                required property var record
                                width: list.width
                                height: 68
                                radius: 7
                                color: record.selected ? Qt.alpha(Theme.accent, 0.10) : hover.hovered ? Qt.alpha(Theme.hover, 0.5) : "transparent"
                                HoverHandler { id: hover }
                                MouseArea { anchors.fill: parent; enabled: row.record.selectable; onClicked: online.playlist.toggle(row.record.key) }
                                RowLayout {
                                    anchors.fill: parent
                                    anchors.margins: 8
                                    spacing: 10
                                    AppCheck {
                                        checked: row.record.selected
                                        enabled: row.record.selectable
                                        Accessible.name: "Select " + row.record.title
                                        onClicked: online.playlist.toggle(row.record.key)
                                    }
                                    Art {
                                        implicitWidth: 44; implicitHeight: 44
                                        RemoteThumbnail { anchors.fill: parent; candidates: row.record.thumbnailCandidates || [] }
                                    }
                                    ColumnLayout {
                                        Layout.fillWidth: true
                                        spacing: 3
                                        Label { text: row.record.position + ". " + row.record.title; color: row.record.selectable ? Theme.text : Theme.muted; elide: Text.ElideRight; Layout.fillWidth: true }
                                        Label { text: row.record.selectable ? (row.record.uploader || Theme.t("common.unknownArtist")) : row.record.reason; color: Theme.muted; font.pixelSize: 11; elide: Text.ElideRight; Layout.fillWidth: true }
                                    }
                                    Label { text: row.record.duration > 0 ? app.time(row.record.duration) : ""; color: Theme.muted; font.pixelSize: 11 }
                                }
                            }
                        }
                    }
                    RowLayout {
                        Layout.fillWidth: true
                        visible: online.playlist.loading || !!online.playlist.message || online.playlist.hasMore || (!!online.playlist.url && !online.playlist.entries.length)
                        AppBusy { visible: online.playlist.loading; running: visible; implicitWidth: 20; implicitHeight: 20 }
                        Label { text: online.playlist.message; color: Theme.muted; wrapMode: Text.WordWrap; Layout.fillWidth: true }
                        FlatButton {
                            text: online.playlist.hasMore ? Theme.t("common.loadMore") : Theme.t("common.retry")
                            visible: online.playlist.hasMore || (online.playlist.url && !online.playlist.entries.length)
                            enabled: !online.playlist.loading
                            onClicked: online.playlist.loadMore()
                        }
                        FlatButton { text: Theme.t("browse.playlist.cancelLoading"); visible: online.playlist.loading; onClicked: online.playlist.cancel() }
                    }
                    RowLayout {
                        Layout.fillWidth: true
                        AppCombo { id: format; model: [Theme.t("browse.format.original"), "MP3"]; Layout.preferredWidth: 170 }
                        Label { text: Theme.t("browse.format.bestSource"); color: Theme.muted; Layout.fillWidth: true }
                    }
                    RowLayout {
                        Layout.fillWidth: true
                        AppField { id: destination; Layout.fillWidth: true; placeholderText: Theme.t("browse.downloadFolder"); Accessible.name: Theme.t("browse.downloadFolder") }
                        FlatButton { text: Theme.t("common.change"); glyph: "folder"; onClicked: { const path = app.chooseFolder(destination.text); if (path) destination.text = path; } }
                    }
                    FlatButton {
                        objectName: "createDownloadedPlaylist"
                        text: Theme.t("browse.playlist.createLocal")
                        glyph: "list-music"
                        checked: dialog.createLocal
                        onClicked: { dialog.createLocal = !dialog.createLocal; if (dialog.createLocal) localName.text = online.playlist.title || Theme.t("browse.playlist.defaultName"); }
                    }
                    AppField {
                        id: localName
                        objectName: "downloadedPlaylistName"
                        visible: dialog.createLocal
                        Layout.fillWidth: true
                        placeholderText: Theme.t("browse.playlist.namePlaceholder")
                        Accessible.name: Theme.t("browse.playlist.namePlaceholder")
                    }
                    Label {
                        visible: dialog.createLocal
                        text: Theme.t("browse.playlist.createHint")
                        color: Theme.muted; wrapMode: Text.WordWrap; Layout.fillWidth: true
                    }
                    AppCheck { id: again; text: Theme.t("browse.playlist.downloadCompletedAgain") }
                }
            }
            // show a subtle bottom fade whenever more options remain below the fold
            Rectangle {
                anchors.left: parent.left
                anchors.right: parent.right
                anchors.bottom: parent.bottom
                height: 22
                visible: form.contentHeight > form.height + 2 && form.contentItem && (form.contentItem.contentY + form.height < form.contentHeight - 4)
                gradient: Gradient {
                    GradientStop { position: 0.0; color: "transparent" }
                    GradientStop { position: 1.0; color: Qt.alpha(Theme.surface, 0.92) }
                }
            }
        }
        Rectangle { Layout.fillWidth: true; implicitHeight: 1; color: Theme.separator }
        RowLayout {
            Layout.fillWidth: true
            spacing: 10
            Item { Layout.fillWidth: true }
            FlatButton {
                text: Theme.t("common.close")
                outlined: true
                onClicked: dialog.close()
            }
            FlatButton {
                objectName: "downloadPlaylistSelection"
                text: dialog.createLocal ? Theme.t("browse.playlist.downloadAndCreate") : Theme.t("browse.playlist.downloadSelected", {count: online.playlist.selectedCount})
                glyph: "download"
                primary: true
                enabled: online.playlist.selectedCount > 0 && !online.playlist.loading && !!destination.text.trim() && (!dialog.createLocal || !!localName.text.trim())
                onClicked: online.playlist.download(format.currentIndex === 0 ? "Original" : "MP3", destination.text, again.checked, dialog.createLocal ? localName.text.trim() : "")
            }
        }
    }
}
