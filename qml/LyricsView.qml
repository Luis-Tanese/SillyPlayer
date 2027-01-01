import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

Rectangle {
    id: view
    color: Theme.surface
    radius: 12
    border.color: Theme.separator
    readonly property var manager: app.lyrics
    readonly property bool modalActive: actions.opened || search.opened || editor.opened || confirm.opened
    readonly property string song: manager.trackId
    readonly property string raw: manager.rawText
    readonly property int currentLine: manager.activeIndex
    property string feedback: ""
    property bool failed: false
    readonly property string sourceLabel: {
        switch (manager.source) {
        case "sidecar": return Theme.t("player.lyrics.source.local");
        case "embedded": return Theme.t("player.lyrics.source.embedded");
        case "manual": return Theme.t("player.lyrics.source.manual");
        case "lrclib": return "LRCLIB";
        default: return "";
        }
    }
    onSongChanged: {
        actions.close();
        editor.close();
        search.close();
        confirm.close();
        resetList();
    }
    // offset and loading changes share the same notify signal as the lines
    onRawChanged: resetList()
    function resetList() {
        feedback = "";
        resume.stop();
        scroll.stop();
        lines.model = manager.lines;
        lines.positionViewAtBeginning();
        Qt.callLater(follow);
    }
    function follow() {
        if (!view || !lines || !manager || !manager.synced || resume.running || lines.moving || bar.pressed || !lines.count) return;
        const index = Math.max(0, currentLine);
        scroll.stop();
        const row = lines.itemAtIndex(index);
        if (!row) {
            lines.positionViewAtIndex(index, ListView.Center);
            return;
        }
        const end = lines.originY + Math.max(0, lines.contentHeight - lines.height);
        scroll.to = Math.max(lines.originY, Math.min(end, row.y + (row.height - lines.height) / 2));
        scroll.start();
    }
    function hold() {
        scroll.stop();
        resume.restart();
    }
    function jump() {
        lines.cancelFlick();
        resume.stop();
        follow();
    }
    onCurrentLineChanged: Qt.callLater(follow)
    Component.onCompleted: resetList()
    Timer {
        id: resume
        interval: 5500
        onTriggered: view.follow()
    }
    NumberAnimation {
        id: scroll
        target: lines
        property: "contentY"
        easing.type: Easing.OutCubic
        duration: 270
    }
    ColumnLayout {
        anchors.fill: parent
        anchors.margins: 10
        spacing: 4
        RowLayout {
            Layout.fillWidth: true
            Label {
                Layout.fillWidth: true
                color: Theme.muted
                font.pixelSize: Theme.fs(12)
                elide: Text.ElideRight
                text: view.manager.hasLyrics
                      ? Theme.t(view.manager.synced ? "player.lyrics.synced" : "player.lyrics.plain") + (view.sourceLabel ? "  ·  " + view.sourceLabel : "")
                      : Theme.t("player.lyrics.title")
            }
            AppBusy { running: visible; visible: view.manager.loading; implicitHeight: 20; implicitWidth: 20 }
            FlatButton {
                glyph: "ellipsis"
                hint: Theme.t("player.lyrics.title") + " · " + Theme.t("player.options")
                onClicked: actions.togglePopup(this, width - actions.width, height)
            }
        }
        Label {
            Layout.fillWidth: true
            text: view.manager.error || view.feedback || (view.manager.loading ? Theme.t("player.lyrics.loading") :
                  view.manager.status === "No lyrics found" ? Theme.t("player.lyrics.notFound") : view.manager.status)
            textFormat: Text.PlainText
            visible: !!text
            color: view.manager.error || (view.feedback && view.failed) ? Theme.danger : Theme.muted
            wrapMode: Text.Wrap
            maximumLineCount: 2
            elide: Text.ElideRight
        }
        Item {
            Layout.fillWidth: true
            Layout.fillHeight: true
            ListView {
                id: lines
                objectName: "lyricsLines"
                anchors.fill: parent
                clip: true
                onHeightChanged: Qt.callLater(view.follow)
                onMovementStarted: view.hold()
                onMovementEnded: view.hold()
                Component.onCompleted: Theme.tuneScroll(this)
                ScrollBar.vertical: ScrollBar {
                    id: bar
                    onPressedChanged: view.hold()
                }
                delegate: RowLayout {
                    id: line
                    required property var modelData
                    required property int index
                    readonly property bool current: index === view.currentLine && view.manager.synced
                    width: lines.width - 10
                    spacing: 0
                    HoverHandler { id: hover }
                    AbstractButton {
                        id: seek
                        Layout.fillWidth: true
                        enabled: view.manager.synced
                        padding: 9
                        Accessible.name: words.text
                        onClicked: { view.manager.seekToLine(line.index); view.jump(); }
                        background: Rectangle {
                            color: seek.hovered || seek.visualFocus ? Theme.hover : "transparent"
                            radius: 8
                        }
                        contentItem: Text {
                            id: words
                            text: line.modelData.text || (view.manager.synced ? "♪" : "")
                            textFormat: Text.PlainText
                            wrapMode: Text.Wrap
                            color: line.current ? Theme.accent : view.manager.synced ? Theme.muted : Theme.text
                            font.pixelSize: Theme.fs(view.width > 440 ? 21 : 18)
                            font.weight: line.current ? Font.Bold : Font.Medium
                        }
                    }
                    FlatButton {
                        visible: view.manager.synced
                        opacity: line.current || hover.hovered || visualFocus ? 1 : 0
                        glyph: "clock"
                        hint: Theme.t("player.lyrics.lineNow")
                        onClicked: { view.manager.calibrateLineNow(line.index); view.jump(); }
                    }
                }
            }
            ColumnLayout {
                anchors.centerIn: parent
                visible: !view.manager.hasLyrics && !view.manager.loading
                Label {
                    Layout.alignment: Qt.AlignHCenter
                    visible: !view.manager.error && !view.manager.status
                    text: Theme.t("player.lyrics.notFound")
                    color: Theme.muted
                }
                RowLayout {
                    FlatButton { text: Theme.t("common.search"); glyph: "search"; primary: true; onClicked: search.open() }
                    FlatButton { text: Theme.t("player.lyrics.edit"); glyph: "file-text"; onClicked: editor.open() }
                }
            }
            FlatButton {
                anchors.bottom: parent.bottom
                anchors.horizontalCenter: parent.horizontalCenter
                visible: resume.running && view.currentLine >= 0
                text: Theme.t("player.lyrics.jump")
                primary: true
                onClicked: view.jump()
            }
        }
        RowLayout {
            Layout.alignment: Qt.AlignHCenter
            visible: view.manager.synced
            spacing: 2
            FlatButton { text: "−250 ms"; onClicked: view.manager.nudgeOffset(-250) }
            Label {
                text: (view.manager.offsetMs > 0 ? "+" : "") + view.manager.offsetMs + " ms"
                color: Theme.text
                horizontalAlignment: Text.AlignHCenter
                Layout.preferredWidth: 80
                Accessible.name: Theme.t("player.lyrics.offset") + " " + text
            }
            FlatButton { text: "+250 ms"; onClicked: view.manager.nudgeOffset(250) }
            FlatButton {
                glyph: "rotate-ccw"
                hint: Theme.t("player.lyrics.resetOffset")
                enabled: !!view.manager.offsetMs
                onClicked: view.manager.setOffsetMs(0)
            }
        }
    }
    AppMenu {
        id: actions
        width: 340
        AppMenuItem { labelKey: "player.lyrics.search"; onTriggered: search.open() }
        AppMenuItem { labelKey: "player.lyrics.edit"; onTriggered: editor.open() }
        AppMenuItem { labelKey: "player.lyrics.refresh"; enabled: !view.manager.loading; onTriggered: { view.feedback = ""; view.manager.refresh(); } }
        AppMenuItem {
            labelKey: "player.lyrics.embed"
            enabled: view.manager.hasLyrics
            onTriggered: {
                const result = view.manager.embedCurrentIntoFile();
                view.failed = !result.ok;
                view.feedback = result.error || result.message;
            }
        }
        AppMenuItem {
            labelKey: "player.lyrics.suppressAuto"
            text: (view.manager.suppressed ? "✓  " : "") + Theme.t(labelKey)
            checked: view.manager.suppressed
            onTriggered: view.manager.setSuppressed(!view.manager.suppressed)
        }
        AppMenuItem { labelKey: "player.lyrics.clear"; enabled: view.manager.hasLyrics; onTriggered: confirm.open() }
    }
    AppDialog {
        id: confirm
        parent: Overlay.overlay
        anchors.centerIn: parent
        width: Math.min(470, parent.width - 40)
        title: Theme.t("player.lyrics.clear")
        ColumnLayout {
            width: confirm.availableWidth
            Label {
                Layout.fillWidth: true
                text: Theme.t("player.lyrics.confirmClear")
                wrapMode: Text.Wrap
                color: Theme.text
            }
            RowLayout {
                Layout.alignment: Qt.AlignRight
                FlatButton { text: Theme.t("common.cancel"); onClicked: confirm.close() }
                FlatButton {
                    text: Theme.t("player.lyrics.clear")
                    danger: true
                    onClicked: { view.manager.clearLyrics(view.manager.suppressed); confirm.close(); }
                }
            }
        }
    }
    AppDialog {
        id: editor
        parent: Overlay.overlay
        anchors.centerIn: parent
        width: Math.min(560, parent.width - 40)
        height: Math.min(620, parent.height - 48)
        title: Theme.t("player.lyrics.edit")
        onOpened: { draft.text = view.raw; draft.forceActiveFocus(); }
        ColumnLayout {
            anchors.fill: parent
            ScrollView {
                Layout.fillWidth: true
                Layout.fillHeight: true
                clip: true
                TextArea {
                    id: draft
                    wrapMode: TextEdit.Wrap
                    textFormat: TextEdit.PlainText
                    color: Theme.text
                    selectByMouse: true
                    placeholderText: Theme.t("player.lyrics.pastePlaceholder")
                    placeholderTextColor: Theme.muted
                    background: Rectangle { color: Theme.surface; radius: 8; border.color: draft.activeFocus ? Theme.accent : Theme.separator }
                }
            }
            RowLayout {
                Layout.alignment: Qt.AlignRight
                FlatButton { text: Theme.t("common.cancel"); onClicked: editor.close() }
                FlatButton {
                    text: Theme.t("player.lyrics.save")
                    primary: true
                    enabled: !!draft.text.trim()
                    onClicked: { view.manager.saveManualLyrics(draft.text); editor.close(); }
                }
            }
        }
    }
    AppDialog {
        id: search
        parent: Overlay.overlay
        anchors.centerIn: parent
        width: Math.min(600, parent.width - 40)
        height: Math.min(540, parent.height - 48)
        title: Theme.t("player.lyrics.search") + " · LRCLIB"
        onOpened: { titleInput.text = app.current.title || ""; artist.text = app.current.artist || ""; titleInput.forceActiveFocus(); }
        onClosed: view.manager.clearSearch()
        function submit() {
            if (!view.manager.searching && titleInput.text.trim()) view.manager.searchOnline(titleInput.text, artist.text);
        }
        ColumnLayout {
            anchors.fill: parent
            RowLayout {
                AppField { id: titleInput; Layout.fillWidth: true; placeholderText: Theme.t("common.title"); onAccepted: search.submit() }
                AppField { id: artist; Layout.fillWidth: true; placeholderText: Theme.t("common.artist"); onAccepted: search.submit() }
                FlatButton { glyph: "search"; hint: Theme.t("common.search"); enabled: !view.manager.searching && !!titleInput.text.trim(); primary: true; onClicked: search.submit() }
            }
            Label {
                Layout.fillWidth: true
                visible: !!text
                color: view.manager.searching ? Theme.muted : Theme.danger
                text: view.manager.searching ? Theme.t("player.lyrics.loading") : view.manager.searchError
                wrapMode: Text.Wrap
            }
            ListView {
                id: matches
                Layout.fillWidth: true
                Layout.fillHeight: true
                model: view.manager.searchResults
                clip: true
                ScrollBar.vertical: ScrollBar {}
                delegate: ItemDelegate {
                    id: result
                    required property var modelData
                    required property int index
                    width: matches.width
                    height: Theme.rowHeight
                    onClicked: { view.manager.pickSearchResult(index); search.close(); }
                    background: Rectangle { radius: 8; color: result.hovered || result.visualFocus ? Theme.hover : "transparent" }
                    contentItem: RowLayout {
                        ColumnLayout {
                            Layout.fillWidth: true
                            Label { Layout.fillWidth: true; text: result.modelData.trackName; textFormat: Text.PlainText; color: Theme.text; elide: Text.ElideRight; font.pixelSize: Theme.fs(14) }
                            Label { Layout.fillWidth: true; text: [result.modelData.artistName, result.modelData.albumName].filter(Boolean).join(" · "); textFormat: Text.PlainText; color: Theme.muted; elide: Text.ElideRight; font.pixelSize: Theme.fs(12) }
                        }
                        Label { text: Theme.t(result.modelData.synced ? "player.lyrics.synced" : "player.lyrics.plain"); color: Theme.accent }
                        Label { text: app.time(result.modelData.duration); color: Theme.muted }
                    }
                }
            }
            FlatButton { Layout.alignment: Qt.AlignRight; text: Theme.t("common.close"); onClicked: search.close() }
        }
    }
}
