import QtQuick
import QtQuick.Controls
import QtQuick.Layouts
import SillyPlayer 1.0

ColumnLayout {
    id: pane
    required property var shell
    readonly property var jobs: online.jobs
    spacing: Theme.pageGap
    RowLayout {
        Layout.fillWidth: true
        Label {
            text: Theme.t("nav.downloads")
            color: Theme.text
            font.pixelSize: Theme.titleSize
            font.weight: Font.DemiBold
        }
        Item {
            Layout.fillWidth: true
        }
        FlatButton {
            text: Theme.t("downloads.clearFailed"); glyph: "trash-2"
            visible: pane.jobs.some(j => j.state === "Failed")
            onClicked: online.clearFailed()
        }
        FlatButton {
            text: Theme.t("downloads.clearDone")
            visible: pane.jobs.some(j => j.state === "Completed" || j.state === "Cancelled")
            onClicked: online.clearCompleted()
        }
    }
    ListView {
        id: jobsView
        objectName: "downloadsList"
        Layout.fillWidth: true
        Layout.fillHeight: true
        Component.onCompleted: Theme.tuneScroll(this)
        model: StableListModel {
            rows: pane.jobs
        }
        clip: true
        spacing: 12
        ScrollBar.vertical: ScrollBar {
        }
        Label {
            anchors.centerIn: parent
            visible: jobsView.count === 0
            text: Theme.t("downloads.empty")
            color: Theme.muted
        }
        delegate: ColumnLayout {
            required property var record
            property var modelData: record
            required property int index
            width: jobsView.width
            spacing: 6
            Label {
                visible: {
                    const jobs = pane.jobs;
                    return index === 0 || (index > 0 && index < jobs.length && jobs[index - 1] !== undefined && jobs[index - 1].state !== modelData.state);
                }
                text: pane.shell ? pane.shell.displayJobState(modelData.state) : (modelData.state || "")
                color: Theme.muted
                font.pixelSize: Theme.fs(12)
                Layout.topMargin: 8
            }
            RowLayout {
                Layout.fillWidth: true
                spacing: 14
                ColumnLayout {
                    Layout.fillWidth: true
                    Label {
                        text: modelData.title
                        color: Theme.text
                        elide: Text.ElideRight
                        Layout.fillWidth: true
                    }
                    Label {
                        text: (modelData.provider === "soundcloud" ? "SoundCloud · " : modelData.provider === "spotify" ? "Spotify · " : modelData.provider === "direct" ? Theme.t("browse.directLink") + " · " : "YouTube · ") + modelData.kind + " · " + modelData.destination
                        color: Theme.muted
                        elide: Text.ElideMiddle
                        font.pixelSize: Theme.fs(11)
                        Layout.fillWidth: true
                    }
                }
                FlatButton {
                    glyph: "pause"
                    hint: Theme.t("downloads.pause")
                    visible: modelData.state === "Active" || modelData.state === "Resolving"
                    onClicked: online.pause(modelData.id)
                }
                FlatButton {
                    glyph: "x"
                    hint: Theme.t("common.cancel")
                    visible: ["Queued", "Active", "Resolving", "Post-processing", "Paused"].includes(modelData.state)
                    onClicked: online.cancel(modelData.id)
                }
                FlatButton {
                    glyph: modelData.state === "Paused" ? "play" : "rotate-ccw"
                    hint: modelData.state === "Paused" ? Theme.t("downloads.resume") : Theme.t("common.retry")
                    visible: modelData.kind !== "Video" && ["Paused", "Interrupted", "Failed", "Cancelled"].includes(modelData.state)
                    onClicked: online.retry(modelData.id)
                }
                FlatButton {
                    glyph: "trash-2"; hint: Theme.t("downloads.removeHistory")
                    visible: ["Failed", "Completed", "Cancelled", "Interrupted", "Paused"].includes(modelData.state)
                    onClicked: online.removeJob(modelData.id)
                }
                FlatButton {
                    glyph: "external-link"
                    hint: Theme.t("downloads.openFile")
                    visible: modelData.state === "Completed"
                    onClicked: app.openFile(modelData.path)
                }
                FlatButton {
                    glyph: "folder"
                    hint: Theme.t("downloads.openFolder")
                    visible: modelData.state === "Completed"
                    onClicked: app.openFile(modelData.path, true)
                }
            }
            AppProgress {
                Layout.fillWidth: true
                id: downloadLine
                objectName: "downloadProgress"
                readonly property double finishedAt: modelData.state === "Completed" ? (modelData.activityAt || 0) : 0
                Timer {
                    id: completion
                    interval: Math.max(1, Math.min(3000, downloadLine.finishedAt + 3000 - Date.now()))
                    running: downloadLine.finishedAt > Date.now() - 3000
                }
                visible: completion.running || ["Active", "Resolving", "Post-processing"].includes(modelData.state)
                from: 0
                to: 100
                value: Math.max(0, modelData.progress)
                indeterminate: modelData.progress <= 0
            }
            Label {
                visible: !!modelData.stage
                text: modelData.stage || ""
                color: Theme.muted
                font.pixelSize: Theme.fs(11)
            }
            RowLayout {
                Layout.fillWidth: true
                spacing: 8
                visible: !!modelData.error || (modelData.kind === "Video" && modelData.state !== "Completed")
                Label {
                    Layout.fillWidth: true
                    Layout.minimumWidth: 0
                    text: modelData.kind === "Video" ? Theme.t("downloads.videoUnsupported") : (modelData.error || "").split("\n").filter(l => l.includes("ERROR:")).slice(-1)[0] || (modelData.error || Theme.t("downloads.failedFallback")).split("\n")[0]
                    color: Theme.danger; elide: Text.ElideRight; font.pixelSize: Theme.fs(11)
                }
                FlatButton {
                    text: Theme.t("common.details"); glyph: "info"
                    Layout.minimumWidth: implicitWidth
                    onClicked: if (pane.shell) pane.shell.showTechnicalDetails(modelData.error || Theme.t("downloads.videoHistoryNote"))
                }
            }
        }
    }
}
