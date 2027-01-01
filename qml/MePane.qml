import QtQuick
import QtQuick.Controls
import QtQuick.Layouts
import SillyPlayer 1.0

Item {
    id: pane
    required property var shell
    property string period: "week"
    property bool artists: false
    property bool insightsOpen: false
    property int revision: 0
    readonly property bool timeTooltipOpen: totalTip.opened || hoverTip.opened
    function dismissTimeTooltip() { totalTime.suppressHover = true; hoverTip.close(); totalTip.close(); }
    property var rows: {
        const observed = revision;
        return pane.visible ? app.statistics.mostPlayed(period, artists) : [];
    }
    property var insightsData: {
        const observed = revision;
        return (pane.visible && pane.insightsOpen) ? app.statistics.insights(period) : ({buckets: [], maxBucket: 0, totalPlays: 0, activeDays: 0, streakDays: 0, topArtist: ({}), topTrack: ({}), peakSummary: "", chartTitle: ""});
    }
    onVisibleChanged: { if (!visible) dismissTimeTooltip(); }
    Connections {
        target: app.statistics
        function onRankingsChanged() { pane.revision++; }
    }
    Connections {
        target: library
        function onChanged() { pane.revision++; }
        function onTracksUpdated(patches) { rankingModel.patchTracks(patches); }
    }
    Timer { interval: 60000; repeat: true; running: pane.visible; onTriggered: pane.revision++ }
    ColumnLayout {
        anchors.fill: parent
        anchors.margins: Theme.pageMargin(pane.width)
        spacing: Theme.pageGap
        Label { text: Theme.t("nav.me"); color: Theme.text; font.pixelSize: Theme.titleSize; font.weight: Font.DemiBold }
        ColumnLayout {
            spacing: 2
            Label { text: Theme.t("me.totalListeningTime"); color: Theme.muted; font.pixelSize: Theme.fs(12) }
            FlatButton {
                id: totalTime
                objectName: "listeningTime"
                property bool suppressHover: false
                text: app.statistics.summary.compact
                font.pixelSize: Theme.fs(28)
                font.weight: Font.Medium
                implicitHeight: Math.max(46, Math.round(46 * Theme.fontScale))
                leftPadding: 0; rightPadding: 12
                Accessible.name: Theme.t("me.totalListeningTimeExact", {exact: app.statistics.summary.exact})
                onHoveredChanged: if (!hovered) suppressHover = false
                Keys.onReturnPressed: clicked()
                Keys.onEnterPressed: clicked()
                onClicked: { suppressHover = true; if (totalTip.opened) totalTip.close(); else totalTip.open(); }
                ToolTip {
                    id: hoverTip
                    objectName: "listeningTimeHoverTooltip"
                    parent: totalTime
                    y: totalTime.height + 4
                    visible: pane.visible && totalTime.hovered && !totalTime.suppressHover && !totalTip.visible
                    text: app.statistics.summary.exact
                    padding: 10
                    background: Rectangle { color: Theme.surface; radius: 6; border.width: 1; border.color: Theme.separator }
                    contentItem: Label { text: hoverTip.text; color: Theme.text; font.pixelSize: Theme.fs(13) }
                }
                Popup {
                    id: totalTip
                    objectName: "listeningTimeTooltip"
                    focus: true
                    y: totalTime.height + 4
                    padding: 10
                    closePolicy: Popup.CloseOnEscape | Popup.CloseOnPressOutsideParent
                    onClosed: totalTime.suppressHover = totalTime.hovered
                    background: Rectangle { color: Theme.surface; radius: 6; border.width: 1; border.color: Theme.separator }
                    contentItem: Label { objectName: "listeningTimeExact"; text: app.statistics.summary.exact; color: Theme.text; font.pixelSize: Theme.fs(13); focus: true; Keys.onEscapePressed: pane.dismissTimeTooltip() }
                }
            }
            Label { text: Theme.t("me.trackingSince", {date: app.statistics.summary.since}); color: Theme.muted; font.pixelSize: Theme.fs(11) }
        }
        RowLayout {
            Layout.fillWidth: true
            spacing: 8
            Label { text: Theme.t("me.mostPlayed"); color: Theme.text; font.pixelSize: Theme.fs(17); Layout.fillWidth: true }
            FlatButton {
                objectName: "toggleInsights"
                text: pane.insightsOpen ? Theme.t("me.hideInsights") : Theme.t("me.insights")
                glyph: pane.insightsOpen ? "chevron-up" : "chevron-down"
                outlined: true
                checked: pane.insightsOpen
                onClicked: pane.insightsOpen = !pane.insightsOpen
            }
            Repeater {
                model: [{id:"day",name:Theme.t("me.period.day")},{id:"week",name:Theme.t("me.period.week")},{id:"month",name:Theme.t("me.period.month")},{id:"all",name:Theme.t("me.period.all")}]
                FlatButton {
                    required property var modelData
                    objectName: "statsPeriod-" + modelData.id
                    text: modelData.name
                    hint: modelData.id === "day" ? Theme.t("me.period.day") : modelData.id === "week" ? Theme.t("me.period.last7Days") : modelData.id === "month" ? Theme.t("me.period.last30Days") : Theme.t("me.period.all")
                    checked: pane.period === modelData.id
                    navigation: true
                    onClicked: pane.period = modelData.id
                }
            }
        }
        ColumnLayout {
            visible: pane.insightsOpen
            Layout.fillWidth: true
            spacing: 12
            GridLayout {
                Layout.fillWidth: true
                columns: pane.width > 760 ? 4 : 2
                columnSpacing: 10
                rowSpacing: 10
                Rectangle {
                    Layout.fillWidth: true; implicitHeight: Math.max(68, statArtistCol.implicitHeight + 20); radius: 8; color: Theme.surface; border.width: 1; border.color: Theme.separator
                    ColumnLayout {
                        id: statArtistCol
                        anchors.fill: parent; anchors.margins: 10; spacing: 2
                        Label { text: Theme.t("me.mostHeardArtist"); color: Theme.muted; font.pixelSize: Theme.fs(11) }
                        Label { text: (pane.insightsData.topArtist && pane.insightsData.topArtist.name) || "-"; color: Theme.text; font.pixelSize: Theme.fs(14); font.weight: Font.DemiBold; elide: Text.ElideRight; Layout.fillWidth: true }
                        Label { text: (pane.insightsData.topArtist && pane.insightsData.topArtist.playCount) ? Theme.t(pane.insightsData.topArtist.playCount === 1 ? "common.plays.one" : "common.plays.other", {count: pane.insightsData.topArtist.playCount}) : Theme.t("me.noPlays"); color: Theme.muted; font.pixelSize: Theme.fs(11) }
                    }
                }
                Rectangle {
                    Layout.fillWidth: true; implicitHeight: Math.max(68, statTrackCol.implicitHeight + 20); radius: 8; color: Theme.surface; border.width: 1; border.color: Theme.separator
                    ColumnLayout {
                        id: statTrackCol
                        anchors.fill: parent; anchors.margins: 10; spacing: 2
                        Label { text: Theme.t("me.topSong"); color: Theme.muted; font.pixelSize: Theme.fs(11) }
                        Label { text: (pane.insightsData.topTrack && pane.insightsData.topTrack.title) || "-"; color: Theme.text; font.pixelSize: Theme.fs(14); font.weight: Font.DemiBold; elide: Text.ElideRight; Layout.fillWidth: true }
                        Label { text: (pane.insightsData.topTrack && pane.insightsData.topTrack.playCount) ? Theme.t(pane.insightsData.topTrack.playCount === 1 ? "common.plays.one" : "common.plays.other", {count: pane.insightsData.topTrack.playCount}) : Theme.t("me.noPlays"); color: Theme.muted; font.pixelSize: Theme.fs(11) }
                    }
                }
                Rectangle {
                    Layout.fillWidth: true; implicitHeight: Math.max(68, statPlaysCol.implicitHeight + 20); radius: 8; color: Theme.surface; border.width: 1; border.color: Theme.separator
                    ColumnLayout {
                        id: statPlaysCol
                        anchors.fill: parent; anchors.margins: 10; spacing: 2
                        Label { text: Theme.t("me.playsActivity"); color: Theme.muted; font.pixelSize: Theme.fs(11) }
                        Label { text: Theme.t((pane.insightsData.totalPlays || 0) === 1 ? "common.plays.one" : "common.plays.other", {count: pane.insightsData.totalPlays || 0}); color: Theme.text; font.pixelSize: Theme.fs(14); font.weight: Font.DemiBold; elide: Text.ElideRight; Layout.fillWidth: true }
                        Label {
                            text: {
                                const artists = pane.insightsData.uniqueArtists || 0;
                                const days = pane.insightsData.activeDays || 0;
                                const streak = pane.insightsData.streakDays || 0;
                                return pane.period === "day"
                                    ? Theme.t(artists === 1 ? "me.dayStreak.one" : "me.dayStreak.other", {count: artists, streak: streak})
                                    : Theme.t(days === 1 ? "me.activeDaysStreak.one" : "me.activeDaysStreak.other", {count: days, streak: streak});
                            }
                            color: Theme.muted; font.pixelSize: Theme.fs(11); elide: Text.ElideRight; Layout.fillWidth: true
                        }
                    }
                }
                Rectangle {
                    Layout.fillWidth: true; implicitHeight: Math.max(68, statPeakCol.implicitHeight + 20); radius: 8; color: Theme.surface; border.width: 1; border.color: Theme.separator
                    ColumnLayout {
                        id: statPeakCol
                        anchors.fill: parent; anchors.margins: 10; spacing: 2
                        Label { text: Theme.t("me.peakListening"); color: Theme.muted; font.pixelSize: Theme.fs(11) }
                        Label { text: pane.insightsData.peakSummary || "-"; color: Theme.text; font.pixelSize: Theme.fs(13); font.weight: Font.DemiBold; elide: Text.ElideRight; Layout.fillWidth: true }
                        Label {
                            readonly property int songsCount: pane.insightsData.uniqueSongs || 0
                            text: Theme.t(songsCount === 1 ? "me.uniqueSongs.one" : "me.uniqueSongs.other", {count: songsCount})
                            color: Theme.muted; font.pixelSize: Theme.fs(11)
                        }
                    }
                }
            }
            Rectangle {
                Layout.fillWidth: true
                implicitHeight: Math.max(116, Math.round(116 * Math.max(1.0, Theme.fontScale)))
                radius: 8
                color: Theme.surface
                border.width: 1
                border.color: Theme.separator
                visible: (pane.insightsData.buckets || []).length > 0
                ColumnLayout {
                    anchors.fill: parent
                    anchors.margins: 12
                    spacing: 6
                    RowLayout {
                        Layout.fillWidth: true
                        Label { text: pane.insightsData.chartTitle || ""; color: Theme.muted; font.pixelSize: Theme.fs(12); Layout.fillWidth: true }
                        Label { text: pane.insightsData.maxBucket > 0 ? Theme.t("me.peak", {plays: Theme.t(pane.insightsData.maxBucket === 1 ? "common.plays.one" : "common.plays.other", {count: pane.insightsData.maxBucket})}) : Theme.t("me.noPlaysInRange"); color: Theme.muted; font.pixelSize: Theme.fs(11) }
                    }
                    RowLayout {
                        Layout.fillWidth: true
                        Layout.fillHeight: true
                        spacing: (pane.insightsData.buckets || []).length > 10 ? 2 : 8
                        Repeater {
                            model: pane.insightsData.buckets || []
                            Item {
                                required property var modelData
                                Layout.fillWidth: true
                                Layout.fillHeight: true
                                readonly property real ratio: pane.insightsData.maxBucket > 0 ? (modelData.count / pane.insightsData.maxBucket) : 0
                                ColumnLayout {
                                    anchors.fill: parent
                                    spacing: 3
                                    Item {
                                        Layout.fillWidth: true
                                        Layout.fillHeight: true
                                        Rectangle {
                                            anchors.bottom: parent.bottom
                                            anchors.horizontalCenter: parent.horizontalCenter
                                            width: Math.min(parent.width, (pane.insightsData.buckets || []).length > 10 ? 12 : 34)
                                            height: modelData.count > 0 ? Math.max(4, Math.round(parent.height * ratio)) : 2
                                            radius: 3
                                            color: modelData.count > 0 ? Theme.accent : Theme.separator
                                            opacity: modelData.count > 0 ? 0.9 : 0.45
                                        }
                                        ToolTip.visible: barHover.containsMouse
                                        ToolTip.text: (modelData.tooltip || modelData.label || "") + ": " + Theme.t(modelData.count === 1 ? "common.plays.one" : "common.plays.other", {count: modelData.count})
                                        MouseArea { id: barHover; anchors.fill: parent; hoverEnabled: true }
                                    }
                                    Label {
                                        Layout.fillWidth: true
                                        text: modelData.label || ""
                                        horizontalAlignment: Text.AlignHCenter
                                        color: Theme.muted
                                        font.pixelSize: Theme.fs(10)
                                        elide: Text.ElideNone
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        RowLayout {
            spacing: 4
            FlatButton { objectName: "statsSongs"; text: Theme.t("music.tab.songs"); navigation: true; checked: !pane.artists; onClicked: pane.artists = false }
            FlatButton { objectName: "statsArtists"; text: Theme.t("music.tab.artists"); navigation: true; checked: pane.artists; onClicked: pane.artists = true }
        }
        ListView {
            id: rankings
            objectName: "statsRankings"
            Layout.fillWidth: true; Layout.fillHeight: true
            clip: true
            spacing: 0
            Component.onCompleted: Theme.tuneScroll(this)
            model: StableListModel { id: rankingModel; rows: pane.rows }
            property var scrollPositions: ({})
            property string shownView: "week:songs"
            function rememberView() {
                scrollPositions[shownView] = contentY;
                shownView = pane.period + (pane.artists ? ":artists" : ":songs");
                const saved = scrollPositions[shownView] || 0;
                Qt.callLater(function() { if (!rankings) return; rankings.cancelFlick(); rankings.contentY = Math.max(0, Math.min(saved, Math.max(0, rankings.contentHeight - rankings.height))); });
            }
            Connections {
                target: pane
                function onPeriodChanged() { rankings.rememberView(); }
                function onArtistsChanged() { rankings.rememberView(); }
            }
            ScrollBar.vertical: ScrollBar {}
            delegate: Item {
                required property var record
                width: rankings.width; height: Theme.rowHeight
                TrackRow {
                    anchors.fill: parent
                    visible: !pane.artists
                    track: pane.artists ? {id:"", duration:0, available:true} : record
                    shell: pane.shell
                    sourceTracks: pane.rows
                    sourceName: Theme.t("me.mostPlayed") + " · " + (pane.period === "day" ? Theme.t("me.period.day") : pane.period === "week" ? Theme.t("me.period.week") : pane.period === "month" ? Theme.t("me.period.month") : Theme.t("me.period.all"))
                    sourceId: "stats:" + pane.period
                    statistic: Theme.t(record.playCount === 1 ? "common.plays.one" : "common.plays.other", {count: record.playCount})
                }
                CollectionRow {
                    anchors.fill: parent
                    visible: pane.artists
                    title: record.name || ""
                    subtitle: Theme.t(record.playCount === 1 ? "common.plays.one" : "common.plays.other", {count: record.playCount})
                    cover: record.cover || ""
                    onClicked: pane.shell.openArtist(record)
                }
            }
            Label {
                anchors.centerIn: parent
                width: parent.width - 24
                visible: rankings.count === 0
                text: Theme.t("me.empty")
                horizontalAlignment: Text.AlignHCenter
                wrapMode: Text.WordWrap
                color: Theme.muted; font.pixelSize: Theme.fs(13)
            }
        }
    }
}
