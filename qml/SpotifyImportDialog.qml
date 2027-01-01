import QtQuick
import QtQuick.Controls
import QtQuick.Layouts
import SillyPlayer 1.0

AppDialog {
    id: dialog
    readonly property var importer: online.spotify
    parent: Overlay.overlay
    anchors.centerIn: parent
    width: Math.min(parent.width - 40, 750)
    height: Math.min(parent.height - 40, 740)
    title: Theme.t("online.spotify.import")
    onClosed: importer.dismiss()
    function openWithState() {
        link.text = importer.url;
        destination.text = app.settings.musicDir;
        create.checked = false;
        again.checked = false;
        open();
    }
    function loadLink() {
        if (link.text.trim() && !importer.loading) {
            create.checked = false;
            importer.load(link.text);
        }
    }
    ColumnLayout {
        anchors.fill: parent
        spacing: 8
        RowLayout {
            AppField {
                id: link
                objectName: "spotifyUrl"
                Layout.fillWidth: true
                placeholderText: Theme.t("online.spotify.placeholder")
                Accessible.name: placeholderText
                onAccepted: dialog.loadLink()
            }
            FlatButton {
                text: Theme.t(dialog.importer.loading ? "common.cancel" : "common.load")
                glyph: dialog.importer.loading ? "x" : "arrow-right"
                enabled: dialog.importer.loading || !!link.text.trim()
                onClicked: dialog.importer.loading ? dialog.importer.cancel() : dialog.loadLink()
            }
        }
        RowLayout {
            visible: !!tracks.count || !!dialog.importer.title
            spacing: 8
            Art {
                visible: !!dialog.importer.cover
                implicitWidth: Theme.coverSize
                implicitHeight: Theme.coverSize
                RemoteThumbnail { anchors.fill: parent; candidates: dialog.importer.cover ? [dialog.importer.cover] : [] }
            }
            ColumnLayout {
                Layout.fillWidth: true
                spacing: 2
                Label {
                    Layout.fillWidth: true
                    text: dialog.importer.title
                    textFormat: Text.PlainText
                    font.pixelSize: Theme.fs(15)
                    font.weight: Font.DemiBold
                    color: Theme.text
                    elide: Text.ElideRight
                }
                Label {
                    Layout.fillWidth: true
                    text: Theme.t("browse.playlist.counts", {selected: dialog.importer.selectedCount, loaded: tracks.count})
                          + (dialog.importer.totalCount > tracks.count ? " / " + dialog.importer.totalCount : "")
                          + (dialog.importer.owner ? "  ·  " + dialog.importer.owner : "")
                    textFormat: Text.PlainText
                    color: Theme.muted
                    font.pixelSize: Theme.fs(12)
                    elide: Text.ElideRight
                }
            }
            FlatButton {
                text: Theme.t(dialog.importer.allSelected ? "common.deselectAll" : "common.selectAll")
                enabled: tracks.count > 0
                onClicked: dialog.importer.toggleAll()
            }
            FlatButton {
                text: Theme.t("online.spotify.selectMissing")
                enabled: tracks.count > 0
                onClicked: dialog.importer.selectNotInLibrary()
            }
        }
        RowLayout {
            visible: dialog.importer.loading || !!dialog.importer.message
            AppBusy { running: visible; visible: dialog.importer.loading; implicitWidth: 20; implicitHeight: 20 }
            Label {
                Layout.fillWidth: true
                text: dialog.importer.message
                textFormat: Text.PlainText
                wrapMode: Text.Wrap
                color: Theme.muted
            }
        }
        ListView {
            id: tracks
            objectName: "spotifyEntries"
            Layout.fillWidth: true
            Layout.fillHeight: true
            clip: true
            model: StableListModel { rows: dialog.importer.entries }
            Component.onCompleted: Theme.tuneScroll(this)
            ScrollBar.vertical: ScrollBar {}
            delegate: Rectangle {
                id: row
                required property var record
                width: tracks.width - 12
                height: Theme.rowHeight
                radius: 8
                color: record.selected ? Qt.alpha(Theme.accent, 0.1) : hover.hovered ? Theme.hover : "transparent"
                HoverHandler { id: hover }
                MouseArea { anchors.fill: parent; enabled: row.record.selectable; onClicked: dialog.importer.toggle(row.record.key) }
                RowLayout {
                    anchors.fill: parent
                    anchors.margins: 8
                    spacing: 8
                    AppCheck {
                        modelDriven: true
                        checked: row.record.selected
                        enabled: row.record.selectable
                        Accessible.name: row.record.title
                        onClicked: dialog.importer.toggle(row.record.key)
                    }
                    Art {
                        implicitWidth: Theme.coverSize
                        implicitHeight: Theme.coverSize
                        RemoteThumbnail { anchors.fill: parent; candidates: row.record.thumbnailCandidates || [] }
                    }
                    ColumnLayout {
                        Layout.fillWidth: true
                        spacing: 2
                        Label {
                            Layout.fillWidth: true
                            text: row.record.position + ". " + row.record.title
                            textFormat: Text.PlainText
                            color: Theme.text
                            font.pixelSize: Theme.fs(14)
                            elide: Text.ElideRight
                        }
                        Label {
                            Layout.fillWidth: true
                            text: (row.record.inLibrary ? Theme.t("online.spotify.alreadyInLibrary") + "  ·  " : "") + (row.record.reason || row.record.artist)
                            textFormat: Text.PlainText
                            color: Theme.muted
                            font.pixelSize: Theme.fs(12)
                            elide: Text.ElideRight
                        }
                    }
                    Label { text: row.record.duration > 0 ? app.time(row.record.duration) : ""; color: Theme.muted; font.pixelSize: Theme.fs(12) }
                    FlatButton {
                        glyph: "pencil"
                        checked: !!row.record.overrideUrl
                        enabled: row.record.selectable
                        hint: Theme.t("online.spotify.replaceSource")
                        onClicked: {
                            replacement.entryKey = row.record.key;
                            audioUrl.text = row.record.overrideUrl;
                            replacement.open();
                        }
                    }
                }
            }
        }
        RowLayout {
            AppCombo {
                id: format
                model: [Theme.t("browse.format.original"), "MP3"]
                Layout.preferredWidth: 156
            }
            AppField {
                id: destination
                Layout.fillWidth: true
                placeholderText: Theme.t("browse.downloadFolder")
                Accessible.name: placeholderText
            }
            FlatButton {
                glyph: "folder"
                hint: Theme.t("browse.downloadFolder")
                onClicked: {
                    const path = app.chooseFolder(destination.text);
                    if (path) destination.text = path;
                }
            }
        }
        RowLayout {
            AppCheck {
                id: create
                text: Theme.t("browse.playlist.createLocal")
                help: Theme.t("browse.playlist.createHint")
                enabled: tracks.count > 0
                onToggled: if (checked) localName.text = dialog.importer.title || Theme.t("browse.playlist.defaultName")
            }
            AppField {
                id: localName
                Layout.fillWidth: true
                visible: create.checked
                placeholderText: Theme.t("browse.playlist.namePlaceholder")
                Accessible.name: placeholderText
            }
        }
        AppCheck { id: again; text: Theme.t("browse.playlist.downloadCompletedAgain") }
        RowLayout {
            Layout.alignment: Qt.AlignRight
            FlatButton { text: Theme.t("common.close"); onClicked: dialog.close() }
            FlatButton {
                text: create.checked ? Theme.t("browse.playlist.downloadAndCreate") : Theme.t("browse.playlist.downloadSelected", {count: dialog.importer.selectedCount})
                glyph: "download"
                primary: true
                enabled: dialog.importer.selectedCount > 0 && !dialog.importer.loading && !!destination.text.trim() && (!create.checked || !!localName.text.trim())
                onClicked: dialog.importer.download(format.currentIndex === 0 ? "Original" : "MP3", destination.text, again.checked, create.checked ? localName.text.trim() : "")
            }
        }
    }
    AppDialog {
        id: replacement
        property string entryKey
        parent: Overlay.overlay
        anchors.centerIn: parent
        width: Math.min(parent.width - 50, 500)
        title: Theme.t("online.spotify.replaceSource")
        onOpened: audioUrl.forceActiveFocus()
        onAccepted: dialog.importer.overrideEntryUrl(entryKey, audioUrl.text)
        ColumnLayout {
            width: replacement.availableWidth
            Label {
                Layout.fillWidth: true
                text: Theme.t("online.spotify.sourceHint")
                color: Theme.muted
                wrapMode: Text.Wrap
            }
            AppField {
                id: audioUrl
                Layout.fillWidth: true
                placeholderText: Theme.t("browse.directPlaceholder")
                Accessible.name: replacement.title
                readonly property bool valid: !text.trim() || /^https?:\/\/[^\s/@?#]+(?:[/?#]\S*)?$/i.test(text.trim())
                onAccepted: if (valid) replacement.accept()
            }
            RowLayout {
                Layout.alignment: Qt.AlignRight
                FlatButton { text: Theme.t("common.cancel"); onClicked: replacement.close() }
                FlatButton { text: Theme.t("common.save"); primary: true; enabled: audioUrl.valid; onClicked: replacement.accept() }
            }
        }
    }
}
