import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

AppDialog {
    id: eqDialog
    objectName: "eqDialog"
    required property var shell
    required property var loader
    parent: Overlay.overlay
    anchors.centerIn: parent
    width: shell ? Math.min(shell.width - 50, 620) : 620
    title: Theme.t("player.eq")
    standardButtons: Dialog.Close
    property var gains: app.settings.eqGains
    property bool savingPreset: false
    property string presetError: ""
    property string detectedHeadphone: ""
    readonly property var builtinPresets: [
        { name: "Flat", gains: [0, 0, 0, 0, 0, 0, 0, 0, 0, 0], custom: false },
        { name: "Bass Boost", gains: [6, 5, 4, 2, 0, 0, 0, 0, 0, 0], custom: false },
        { name: "Rock", gains: [4, 3, 1, -1, -2, 1, 3, 4, 4, 3], custom: false },
        { name: "Pop", gains: [-1, 1, 3, 4, 3, 0, -1, -1, 1, 2], custom: false },
        { name: "Classical", gains: [3, 2, 0, 0, -1, -1, 0, 2, 3, 4], custom: false }
    ]
    readonly property var customPresets: app.settings.eqCustomPresets || []
    readonly property var presetNames: builtinPresets.map(p => p.name).concat(customPresets.map(p => p.name), ["Custom"])
    readonly property var activeCustomPreset: customPresets.find(p => p.name === eqPreset.currentText) || null
    function syncCombo() {
        const idx = presetNames.indexOf(app.settings.eqPreset || "Flat");
        eqPreset.currentIndex = idx >= 0 ? idx : presetNames.length - 1;
    }
    onAboutToShow: {
        gains = (app.settings.eqGains || [0,0,0,0,0,0,0,0,0,0]).slice();
        savingPreset = false;
        presetError = "";
        detectedHeadphone = app.detectedHeadphoneName();
        syncCombo();
    }
    onPresetNamesChanged: if (opened) syncCombo()
    Connections {
        target: app
        function onSettingsChanged() {
            if (eqDialog.opened && !eqDialog.savingPreset && !eqDialog.eqCommitPending) {
                eqDialog.gains = (app.settings.eqGains || [0,0,0,0,0,0,0,0,0,0]).slice();
                eqDialog.syncCombo();
            }
        }
    }
    property bool eqCommitPending: false
    Timer {
        id: eqCommitTimer
        interval: 180
        onTriggered: eqDialog.flushPendingEq()
    }
    function flushPendingEq() {
        if (!eqCommitPending) return;
        eqCommitPending = false;
        eqCommitTimer.stop();
        app.applyEq(eqEnabled.checked, gains, "Custom");
        syncCombo();
    }
    onClosed: { flushPendingEq(); if (shell && loader) shell.scheduleUnload(loader); }
    function apply(values, presetName) {
        eqCommitPending = false;
        eqCommitTimer.stop();
        gains = values;
        app.applyEq(eqEnabled.checked, values, presetName || "Custom");
        syncCombo();
    }
    function preview(values) {
        gains = values;
        app.previewEq(eqEnabled.checked, values);
        eqCommitPending = true;
        eqCommitTimer.restart();
    }
    function commitDsp() { app.applyDsp(autoPreampCheck.checked, preampSlider.value, bassSlider.value, trebleSlider.value, monoCheck.checked); }
    ColumnLayout {
        width: parent.width
        spacing: 14
        RowLayout {
            Layout.fillWidth: true
            spacing: 8
            AppCheck {
                id: eqEnabled
                text: Theme.t("common.enabled")
                checked: app.settings.eqEnabled
                onToggled: app.applyEq(checked, eqDialog.gains, eqPreset.currentText)
            }
            AppCombo {
                id: eqPreset
                objectName: "eqPresetCombo"
                model: eqDialog.presetNames
                Layout.minimumWidth: 160
                onActivated: {
                    const chosen = currentText;
                    const builtin = eqDialog.builtinPresets.find(p => p.name === chosen);
                    if (builtin) { eqDialog.apply(builtin.gains.slice(), chosen); return; }
                    const saved = eqDialog.customPresets.find(p => p.name === chosen);
                    if (saved) eqDialog.apply((saved.gains || []).slice(), saved.name);
                }
            }
            Item {
                Layout.fillWidth: true
            }
            FlatButton {
                objectName: "saveEqPresetButton"
                text: eqDialog.activeCustomPreset ? Theme.t("player.eq.updatePreset") : Theme.t("player.eq.savePreset")
                glyph: "plus"
                outlined: true
                onClicked: {
                    eqPresetName.text = eqDialog.activeCustomPreset ? eqDialog.activeCustomPreset.name : "";
                    eqDialog.presetError = "";
                    eqDialog.savingPreset = true;
                    eqPresetName.forceActiveFocus();
                }
            }
            FlatButton {
                objectName: "deleteEqPresetButton"
                visible: !!eqDialog.activeCustomPreset
                glyph: "trash-2"
                hint: Theme.t("player.eq.deletePreset")
                danger: true
                onClicked: {
                    if (eqDialog.activeCustomPreset) app.deleteEqPreset(eqDialog.activeCustomPreset.id);
                    eqDialog.syncCombo();
                }
            }
            FlatButton {
                text: Theme.t("common.reset")
                onClicked: {
                    eqPreset.currentIndex = 0;
                    eqDialog.apply([0, 0, 0, 0, 0, 0, 0, 0, 0, 0], "Flat");
                }
            }
        }
        Rectangle {
            Layout.fillWidth: true
            visible: eqDialog.savingPreset
            implicitHeight: savePresetCol.implicitHeight + 20
            radius: 8; color: Theme.surface; border.width: 1; border.color: Theme.separator
            ColumnLayout {
                id: savePresetCol
                anchors.fill: parent; anchors.margins: 10; spacing: 8
                RowLayout {
                    Layout.fillWidth: true; spacing: 8
                    AppField {
                        id: eqPresetName
                        objectName: "eqPresetNameField"
                        Layout.fillWidth: true
                        placeholderText: Theme.t("player.eq.presetNamePlaceholder")
                        onAccepted: {
                            if (text.trim().length > 0) {
                                const res = app.saveEqPreset(text.trim(), eqDialog.gains);
                                if (res.ok) { eqDialog.savingPreset = false; eqDialog.presetError = ""; eqDialog.syncCombo(); }
                                else eqDialog.presetError = res.error || Theme.t("player.eq.saveFailed");
                            }
                        }
                    }
                    FlatButton {
                        text: Theme.t("common.cancel")
                        onClicked: { eqDialog.savingPreset = false; eqDialog.presetError = ""; }
                    }
                    FlatButton {
                        objectName: "confirmSaveEqPreset"
                        text: Theme.t("common.save"); glyph: "check"; primary: true
                        enabled: eqPresetName.text.trim().length > 0
                        onClicked: {
                            const res = app.saveEqPreset(eqPresetName.text.trim(), eqDialog.gains);
                            if (res.ok) { eqDialog.savingPreset = false; eqDialog.presetError = ""; eqDialog.syncCombo(); }
                            else eqDialog.presetError = res.error || Theme.t("player.eq.saveFailed");
                        }
                    }
                }
                Label { visible: !!eqDialog.presetError; text: eqDialog.presetError; color: Theme.danger; font.pixelSize: Theme.fs(12) }
            }
        }
        RowLayout {
            Layout.fillWidth: true
            Repeater {
                model: ["31", "62", "125", "250", "500", "1k", "2k", "4k", "8k", "16k"]
                ColumnLayout {
                    required property string modelData
                    required property int index
                    Layout.fillWidth: true
                    AppSlider {
                        orientation: Qt.Vertical
                        from: -12
                        to: 12
                        stepSize: 1
                        value: eqDialog.gains[index] || 0
                        Layout.preferredHeight: 160
                        Layout.alignment: Qt.AlignHCenter
                        onMoved: {
                            let g = eqDialog.gains.slice();
                            g[index] = value;
                            eqPreset.currentIndex = eqDialog.presetNames.length - 1;
                            eqDialog.preview(g);
                        }
                        Accessible.name: Theme.t("player.eq.bandGain", {band: modelData})
                    }
                    Label {
                        text: modelData
                        color: Theme.muted
                        font.pixelSize: Theme.fs(10)
                        Layout.alignment: Qt.AlignHCenter
                    }
                }
            }
        }
        Rectangle { Layout.fillWidth: true; height: 1; color: Theme.separator }
        Flow {
            Layout.fillWidth: true; spacing: 12
            AppCheck { id: autoPreampCheck; objectName: "eqAutoPreampCheck"; text: Theme.t("player.eq.autoPreamp"); help: Theme.t("player.eq.autoPreamp.desc"); checked: app.settings.eqAutoPreamp !== undefined ? !!app.settings.eqAutoPreamp : true; onToggled: eqDialog.commitDsp() }
            AppCheck { id: monoCheck; objectName: "eqMonoCheck"; text: Theme.t("player.eq.mono"); help: Theme.t("player.eq.mono.desc"); checked: !!app.settings.monoAudio; onToggled: eqDialog.commitDsp() }
            FlatButton { text: Theme.t("player.eq.saveForDevice"); outlined: true; onClicked: app.saveDeviceEqPreset(app.settings.audioDevice || "auto") }
        }
        GridLayout {
            Layout.fillWidth: true; columns: 3; columnSpacing: 10; rowSpacing: 6
            Label { text: Theme.t("player.eq.preamp"); color: Theme.muted; font.pixelSize: Theme.fs(12) }
            AppSlider { id: preampSlider; objectName: "eqPreampSlider"; from: -12; to: 12; stepSize: 0.5; decimals: 1; suffix: " dB"; value: Number(app.settings.eqPreamp) || 0; Layout.fillWidth: true; onMoved: if (!pressed) eqDialog.commitDsp(); onPressedChanged: if (!pressed) eqDialog.commitDsp() }
            Label { text: (preampSlider.value >= 0 ? "+" : "") + preampSlider.value.toFixed(1) + " dB"; color: Theme.muted; font.pixelSize: Theme.fs(11); Layout.preferredWidth: 52; horizontalAlignment: Text.AlignRight }
            Label { text: Theme.t("player.eq.bass"); color: Theme.muted; font.pixelSize: Theme.fs(12) }
            AppSlider { id: bassSlider; objectName: "eqBassSlider"; from: -12; to: 12; stepSize: 0.5; decimals: 1; suffix: " dB"; value: Number(app.settings.eqBass) || 0; Layout.fillWidth: true; onMoved: if (!pressed) eqDialog.commitDsp(); onPressedChanged: if (!pressed) eqDialog.commitDsp() }
            Label { text: (bassSlider.value >= 0 ? "+" : "") + bassSlider.value.toFixed(1) + " dB"; color: Theme.muted; font.pixelSize: Theme.fs(11); Layout.preferredWidth: 52; horizontalAlignment: Text.AlignRight }
            Label { text: Theme.t("player.eq.treble"); color: Theme.muted; font.pixelSize: Theme.fs(12) }
            AppSlider { id: trebleSlider; objectName: "eqTrebleSlider"; from: -12; to: 12; stepSize: 0.5; decimals: 1; suffix: " dB"; value: Number(app.settings.eqTreble) || 0; Layout.fillWidth: true; onMoved: if (!pressed) eqDialog.commitDsp(); onPressedChanged: if (!pressed) eqDialog.commitDsp() }
            Label { text: (trebleSlider.value >= 0 ? "+" : "") + trebleSlider.value.toFixed(1) + " dB"; color: Theme.muted; font.pixelSize: Theme.fs(11); Layout.preferredWidth: 52; horizontalAlignment: Text.AlignRight }
        }
        Rectangle { Layout.fillWidth: true; height: 1; color: Theme.separator }
        RowLayout {
            Layout.fillWidth: true; spacing: 6
            Label { text: Theme.t("player.eq.autoEqTitle"); color: Theme.text; font.pixelSize: Theme.fs(13); font.weight: Font.Medium }
            HelpButton { explanation: Theme.t("player.eq.autoEqHelp") }
        }
        RowLayout {
            Layout.fillWidth: true; spacing: 8
            AppField { id: autoEqSearch; objectName: "autoEqSearchField"; search: true; Layout.fillWidth: true; placeholderText: Theme.t("player.eq.autoEqPlaceholder"); onAccepted: app.autoEq.search(text) }
            FlatButton { text: Theme.t("player.eq.autoEqSearch"); glyph: "search"; outlined: true; enabled: !app.autoEq.busy && autoEqSearch.text.trim().length > 0; onClicked: app.autoEq.search(autoEqSearch.text) }
        }
        FlatButton {
            visible: eqDialog.detectedHeadphone.length > 0
            text: Theme.t("player.eq.autoEqUseConnected", {name: eqDialog.detectedHeadphone})
            glyph: "headphones"
            outlined: true
            enabled: !app.autoEq.busy
            onClicked: {
                autoEqSearch.text = eqDialog.detectedHeadphone;
                app.autoEq.search(eqDialog.detectedHeadphone);
            }
        }
        Label { visible: !!app.autoEq.status; text: app.autoEq.status; color: Theme.muted; font.pixelSize: Theme.fs(11); wrapMode: Text.WordWrap; Layout.fillWidth: true }
        ListView {
            visible: (app.autoEq.results || []).length > 0; Layout.fillWidth: true; Layout.preferredHeight: visible ? Math.min(144, count * 36) : 0; clip: true
            Component.onCompleted: Theme.tuneScroll(this)
            model: app.autoEq.results || []; ScrollBar.vertical: ScrollBar {}
            delegate: FlatButton { required property var modelData; width: ListView.view.width; glyph: "headphones"; text: modelData.name + " · " + modelData.source; onClicked: app.autoEq.fetchProfile(modelData.path, modelData.name) }
        }
    }
}
