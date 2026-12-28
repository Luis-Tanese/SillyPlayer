import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

ColumnLayout {
    id: syncSettings
    Component.onCompleted: app.sync.refreshAddresses()
    Layout.fillWidth: true
    spacing: 10
    property var conflictRows: app.sync.conflicts
    property string bulkPeer: ""
    property var bulkSnapshot: []
    readonly property var songConflictCounts: {
        var counts = {};
        for (var i = 0; i < conflictRows.length; ++i) {
            var row = conflictRows[i];
            if (row.entity === "tracks") counts[row.peer] = (counts[row.peer] || 0) + 1;
        }
        return counts;
    }
    function chooseAll(row, checked) {
        if (!checked) { bulkPeer = ""; bulkSnapshot = []; return; }
        bulkPeer = row.peer;
        bulkSnapshot = conflictRows.filter(function(item) {
            return item.peer === row.peer && item.entity === "tracks";
        }).map(function(item) {
            return {id: item.id, peer: item.peer, entity: item.entity, revision: item.revision, remote: item.remote};
        });
    }
    function appliesToAll(row) {
        return row.entity === "tracks" && bulkPeer === row.peer && bulkSnapshot.length > 0;
    }
    function choose(row, usePhone) {
        if (appliesToAll(row)) {
            var snapshot = bulkSnapshot;
            bulkPeer = ""; bulkSnapshot = [];
            app.sync.resolveMany(snapshot, usePhone);
        } else app.sync.resolve(row.id, usePhone, row.revision, row.remote);
    }
    function fieldLabels() {
        return {
            entries: Theme.t("sync.field.playlistOrder"),
            volumePercent: Theme.t("sync.field.songVolume"),
            audioHash: Theme.t("sync.field.audioFile"),
            artHash: Theme.t("sync.field.artwork"),
            position: Theme.t("sync.field.playlistOrder"),
            deletion: Theme.t("sync.field.removal"),
            title: Theme.t("common.title"),
            artist: Theme.t("common.artist"),
            album: Theme.t("common.album"),
            speed: Theme.t("player.speed"),
            nightcore: Theme.t("sync.field.nightcoreDaycore")
        };
    }
    function details(row) {
        try {
            var desktop = JSON.parse(row.local), phone = JSON.parse(row.remote), fields = JSON.parse(row.fields)
            var labels = fieldLabels()
            return fields.map(function(field) {
                function value(record) { if (field === "entries") return (record === desktop ? row.localOrder : row.remoteOrder).join(" → "); if (!record) return Theme.t("sync.value.removed"); if (field === "audioHash" || field === "artHash") return Theme.t("sync.value.changed"); return record[field] === undefined ? Theme.t("sync.value.unchanged") : String(record[field]) }
                return (labels[field] || field) + "\n" + Theme.t("sync.deviceDesktop") + ": " + value(desktop) + "\n" + Theme.t("sync.devicePhone") + ": " + value(phone)
            }).join("\n\n")
        } catch (error) { return Theme.t("sync.reviewChangeFallback") }
    }
    function title(row) {
        if (row.label) return Theme.t("sync.reviewTitle", {label: row.label})
        try { var value = JSON.parse(row.local) || JSON.parse(row.remote); return Theme.t("sync.reviewTitle", {label: value.title || value.name || (row.entity === "members" ? Theme.t("sync.playlistEntry") : Theme.t("sync.libraryChange"))}) }
        catch (error) { return Theme.t("sync.reviewFallback") }
    }
    function consequence(row, phone) {
        try {
            var value = JSON.parse(phone ? row.remote : row.local)
            if (!value) return Theme.t("sync.removeSong")
            return Theme.t("sync.useVersion", {device: Theme.t(phone ? "sync.devicePhone" : "sync.deviceDesktop")})
        } catch (error) { return Theme.t("sync.applyVersion") }
    }
    Label { text: Theme.t("settings.category.sync"); color: Theme.text; font.pixelSize: Theme.titleSize; font.weight: Font.DemiBold }
    Rectangle {
        Layout.fillWidth: true
        implicitHeight: syncMainCard.implicitHeight + Theme.cardPadding * 2
        radius: 10
        color: Theme.surface
        border.width: 1
        border.color: Theme.separator
        ColumnLayout {
            id: syncMainCard
            anchors.fill: parent
            anchors.margins: Theme.cardPadding
            spacing: 8
            RowLayout {
                Layout.fillWidth: true
                spacing: 10
                AppCheck { text: Theme.t("sync.enableWifi"); help: Theme.t("sync.hint"); checked: app.sync.enabled; onToggled: app.sync.setEnabled(checked); Layout.fillWidth: true }
                Label { text: app.sync.status; color: app.sync.enabled ? Theme.accent : Theme.muted; font.pixelSize: 12 }
            }
            AppCheck {
                visible: app.sync.enabled
                text: Theme.t("sync.discovery")
                help: Theme.t("sync.discoveryHelp")
                checked: app.sync.discoveryEnabled
                onToggled: app.sync.setDiscoveryEnabled(checked)
            }
            AppCheck {
                objectName: "syncShuffleBlacklistCheck"
                visible: app.sync.enabled
                text: Theme.t("sync.shuffleBlacklist")
                help: Theme.t("sync.shuffleBlacklistHelp")
                checked: app.sync.syncShuffleBlacklist
                onToggled: app.sync.setSyncShuffleBlacklist(checked)
            }
            property string usbStatus: ""
            property bool usbOk: true
            property bool usbNeedsAdb: false
            function chosenAddress() {
                const list = app.sync.addresses || [];
                return list[address.currentIndex] || list[0] || "127.0.0.1";
            }
            function applyUsbResult(res) {
                if (!res || !res.message) return;
                syncMainCard.usbOk = !!res.ok;
                syncMainCard.usbStatus = res.message;
                syncMainCard.usbNeedsAdb = !!res.adbNotFound;
                if (res.ok) {
                    Qt.callLater(function() {
                        const usbIdx = (app.sync.addresses || []).indexOf("127.0.0.1");
                        if (usbIdx >= 0) address.currentIndex = usbIdx;
                    });
                }
            }
            RowLayout {
                Layout.fillWidth: true
                spacing: 10
                visible: app.sync.enabled
                AppCombo { id: address; model: (app.sync.addresses || []).map(a => a === "127.0.0.1" ? "127.0.0.1 (USB)" : a); Layout.fillWidth: true }
                FlatButton { glyph: "refresh-cw"; hint: Theme.t("common.refresh"); outlined: true; onClicked: app.sync.refreshAddresses() }
                FlatButton { text: Theme.t("sync.pairPhone"); glyph: "plus"; primary: true; onClicked: app.sync.pair(syncMainCard.chosenAddress()) }
            }
            Flow {
                Layout.fillWidth: true
                spacing: 10
                visible: app.sync.enabled
                Row {
                    FlatButton { text: Theme.t("sync.prepareLibrary"); outlined: true; enabled: !app.sync.busy; onClicked: app.sync.prepare() }
                    HelpButton { anchors.verticalCenter: parent.verticalCenter; explanation: Theme.t("sync.prepareHelp") }
                }
                Row {
                    FlatButton {
                        objectName: "enableUsbSyncBtn"
                        text: Theme.t("sync.enableUsb")
                        outlined: true
                        onClicked: syncMainCard.applyUsbResult(app.sync.enableUsbSync())
                    }
                    HelpButton { anchors.verticalCenter: parent.verticalCenter; explanation: Theme.t("sync.usbHelp") }
                }
                FlatButton {
                    objectName: "locateAdbBtn"
                    visible: syncMainCard.usbNeedsAdb
                    text: Theme.t("sync.locateAdb")
                    glyph: "folder-search"
                    outlined: true
                    onClicked: syncMainCard.applyUsbResult(app.sync.chooseAdb())
                }
            }
            Label { visible: app.sync.enabled && syncMainCard.usbStatus.length > 0; text: syncMainCard.usbStatus; color: syncMainCard.usbOk ? Theme.accent : Theme.danger; font.pixelSize: 12; wrapMode: Text.WordWrap; Layout.fillWidth: true }
            AppProgress {
                visible: app.sync.busy
                Layout.fillWidth: true
                indeterminate: app.sync.progress < 0
                value: Math.max(0, app.sync.progress)
            }
            Label { visible: !!app.sync.pairingLink; text: Theme.t("sync.pairWarning"); color: Theme.muted; font.pixelSize: 12; wrapMode: Text.WordWrap; Layout.fillWidth: true }
            Rectangle {
                visible: !!app.sync.pairingQr
                Layout.preferredWidth: 316
                Layout.preferredHeight: visible ? 316 : 0
                radius: 12
                color: "#ffffff"
                Image {
                    anchors.fill: parent
                    anchors.margins: 10
                    source: app.sync.pairingQr
                    sourceSize: Qt.size(640, 640)
                    fillMode: Image.PreserveAspectFit
                    smooth: false
                }
            }
            FlatButton { visible: !!app.sync.pairingLink; text: Theme.t("sync.copyPairingLink"); glyph: "copy"; outlined: true; onClicked: app.sync.copyLink() }
        }
    }
    Rectangle {
        visible: app.sync.devices.length > 0
        Layout.fillWidth: true
        implicitHeight: devicesCard.implicitHeight + Theme.cardPadding * 2
        radius: 10
        color: Theme.surface
        border.width: 1
        border.color: Theme.separator
        ColumnLayout {
            id: devicesCard
            anchors.fill: parent
            anchors.margins: Theme.cardPadding
            spacing: 10
            Label { text: Theme.t("sync.pairedDevices"); color: Theme.text; font.pixelSize: 15; font.weight: Font.Medium }
            Repeater {
                model: app.sync.devices
                RowLayout {
                    required property var modelData
                    Layout.fillWidth: true
                    spacing: 8
                    Label { text: modelData.name; color: Theme.text; Layout.fillWidth: true; elide: Text.ElideRight }
                    FlatButton { text: Theme.t("sync.pairAgain"); outlined: true; enabled: app.sync.enabled; onClicked: app.sync.pair(syncMainCard.chosenAddress(), modelData.id) }
                    FlatButton { text: Theme.t("sync.unpair"); glyph: "link-2-off"; outlined: true; danger: true; onClicked: app.sync.revoke(modelData.id) }
                }
            }
        }
    }
    Label {
        text: app.sync.resolutionSummary.message || ""
        visible: text.length > 0
        color: Theme.muted
        wrapMode: Text.WordWrap
        Layout.fillWidth: true
    }
    readonly property var songConflictGroups: {
        var groups = {};
        for (var i = 0; i < conflictRows.length; ++i) {
            var row = conflictRows[i];
            if (row.entity !== "tracks") continue;
            if (!groups[row.peer]) groups[row.peer] = [];
            groups[row.peer].push({id: row.id, peer: row.peer, entity: row.entity, revision: row.revision, remote: row.remote});
        }
        return Object.keys(groups).map(function(peer) { return {peer: peer, items: groups[peer]}; }).filter(function(g) { return g.items.length > 1; });
    }
    function fieldDiffs(row) {
        try {
            var desktop = JSON.parse(row.local), phone = JSON.parse(row.remote), fields = JSON.parse(row.fields);
            var labels = fieldLabels();
            return fields.map(function(field) {
                function value(record) {
                    if (field === "entries") return (record === desktop ? row.localOrder : row.remoteOrder).join(" → ");
                    if (!record) return Theme.t("sync.value.removed");
                    if (field === "audioHash" || field === "artHash") return Theme.t("sync.value.changed");
                    return record[field] === undefined ? Theme.t("sync.value.unchanged") : String(record[field]);
                }
                return {label: labels[field] || field, desktop: value(desktop), phone: value(phone)};
            });
        } catch (error) { return []; }
    }
    FlatButton {
        text: Theme.t("sync.cancelRemaining")
        visible: app.sync.busy && app.sync.resolutionSummary.total > 0
        onClicked: app.sync.cancelResolutions()
    }
    Repeater {
        model: syncSettings.songConflictGroups
        Rectangle {
            required property var modelData
            Layout.fillWidth: true
            implicitHeight: bulkBanner.implicitHeight + 20
            radius: 8
            color: Theme.surface
            ColumnLayout {
                id: bulkBanner
                anchors.fill: parent
                anchors.margins: 10
                spacing: 8
                Label {
                    text: Theme.t("sync.songConflicts", {count: modelData.items.length})
                    color: Theme.text
                    font.weight: Font.Medium
                    Layout.fillWidth: true
                }
                Label {
                    text: Theme.t("sync.songConflictsDesc", {count: modelData.items.length})
                    color: Theme.muted
                    font.pixelSize: 12
                    wrapMode: Text.WordWrap
                    Layout.fillWidth: true
                }
                RowLayout {
                    spacing: 8
                    FlatButton {
                        text: Theme.t("sync.conflict.keepDesktopAll") + " (" + modelData.items.length + ")"
                        primary: true
                        enabled: !app.sync.busy
                        onClicked: app.sync.resolveMany(modelData.items, false)
                    }
                    FlatButton {
                        text: Theme.t("sync.conflict.keepPhoneAll") + " (" + modelData.items.length + ")"
                        outlined: true
                        enabled: !app.sync.busy
                        onClicked: app.sync.resolveMany(modelData.items, true)
                    }
                }
            }
        }
    }
    ListView {
        id: conflictList
        Layout.fillWidth: true
        Layout.preferredHeight: Math.min(640, contentHeight)
        clip: true
        spacing: 16
        cacheBuffer: 120
        Component.onCompleted: Theme.tuneScroll(this)
        model: syncSettings.conflictRows
        ScrollBar.vertical: ScrollBar {}
        delegate: Rectangle {
            id: conflictCard
            required property var modelData
            // compute parsed field diffs once per conflict delegate instead of calling JSON.parse repeatedly
            readonly property var parsedDiffs: syncSettings.fieldDiffs(modelData)
            width: conflictList.width
            implicitHeight: conflictRow.implicitHeight + 24
            radius: 10
            color: Theme.surface
            border.width: 1
            border.color: Theme.separator
            ColumnLayout {
                id: conflictRow
                anchors.fill: parent
                anchors.margins: 12
                spacing: 8
                RowLayout {
                    Layout.fillWidth: true
                    spacing: 8
                    Label { text: syncSettings.title(conflictCard.modelData); color: Theme.text; font.pixelSize: 14; font.weight: Font.DemiBold; Layout.fillWidth: true; wrapMode: Text.WordWrap }
                    FlatButton {
                        text: syncSettings.appliesToAll(conflictCard.modelData) ? Theme.t("sync.conflict.keepDesktopAll") : Theme.t("sync.conflict.keepDesktop")
                        primary: true
                        enabled: !app.sync.busy
                        onClicked: syncSettings.choose(conflictCard.modelData, false)
                    }
                    FlatButton {
                        text: syncSettings.appliesToAll(conflictCard.modelData) ? Theme.t("sync.conflict.keepPhoneAll") : Theme.t("sync.conflict.keepPhone")
                        outlined: true
                        enabled: !app.sync.busy
                        onClicked: syncSettings.choose(conflictCard.modelData, true)
                    }
                }
                AppCheck {
                    visible: conflictCard.modelData.entity === "tracks" && (syncSettings.songConflictCounts[conflictCard.modelData.peer] || 0) > 1
                    text: Theme.t("sync.applyToAll", {count: syncSettings.appliesToAll(conflictCard.modelData) ? syncSettings.bulkSnapshot.length : (syncSettings.songConflictCounts[conflictCard.modelData.peer] || 0)})
                    checked: syncSettings.appliesToAll(conflictCard.modelData)
                    enabled: !app.sync.busy
                    onToggled: syncSettings.chooseAll(conflictCard.modelData, checked)
                }
                Label {
                    visible: syncSettings.appliesToAll(conflictCard.modelData)
                    text: Theme.t("sync.applyToAllNote")
                    color: Theme.muted
                    font.pixelSize: 12
                    wrapMode: Text.WordWrap
                    Layout.fillWidth: true
                }
                Repeater {
                    model: conflictCard.parsedDiffs
                    RowLayout {
                        required property var modelData
                        Layout.fillWidth: true
                        spacing: 8
                        Rectangle {
                            Layout.fillWidth: true
                            Layout.preferredWidth: 1
                            implicitHeight: desktopCol.implicitHeight + 12
                            radius: 6
                            color: Qt.alpha(Theme.hover, 0.45)
                            ColumnLayout {
                                id: desktopCol
                                anchors.fill: parent
                                anchors.margins: 6
                                spacing: 2
                                Label { text: modelData.label + " · " + Theme.t("sync.deviceDesktop"); color: Theme.accent; font.pixelSize: 10; font.weight: Font.Medium }
                                Label { text: modelData.desktop; color: Theme.text; font.pixelSize: 12; wrapMode: Text.WrapAnywhere; Layout.fillWidth: true }
                            }
                        }
                        Rectangle {
                            Layout.fillWidth: true
                            Layout.preferredWidth: 1
                            implicitHeight: phoneCol.implicitHeight + 12
                            radius: 6
                            color: Qt.alpha(Theme.hover, 0.45)
                            ColumnLayout {
                                id: phoneCol
                                anchors.fill: parent
                                anchors.margins: 6
                                spacing: 2
                                Label { text: modelData.label + " · " + Theme.t("sync.devicePhone"); color: Theme.muted; font.pixelSize: 10; font.weight: Font.Medium }
                                Label { text: modelData.phone; color: Theme.text; font.pixelSize: 12; wrapMode: Text.WrapAnywhere; Layout.fillWidth: true }
                            }
                        }
                    }
                }
                Label { visible: conflictCard.parsedDiffs.length === 0; text: visible ? syncSettings.details(conflictCard.modelData) : ""; color: Theme.muted; font.pixelSize: 11; Layout.fillWidth: true; wrapMode: Text.WrapAnywhere }
                Label { text: Theme.t("sync.conflict.desktopNote"); color: Theme.muted; font.pixelSize: 11; wrapMode: Text.WordWrap; Layout.fillWidth: true }
            }
        }
    }
}
