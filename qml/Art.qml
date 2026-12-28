import QtQuick
import QtQuick.Controls
import QtQuick.Window

Rectangle {
    id: art
    property string source: ""
    readonly property bool fillSquare: (typeof app !== "undefined" && app && app.settings && app.settings.cropArtwork !== undefined) ? !!app.settings.cropArtwork : true
    // pick tight DPR-aware tiers so covers stay crisp without oversized pixmap allocations
    readonly property int decodeSize: {
        const px = Math.max(width, height) * Screen.devicePixelRatio;
        return px <= 44 ? 48 : px <= 84 ? 88 : px <= 140 ? 144 : px <= 280 ? 288 : 448;
    }
    readonly property bool isLocalSource: !!art.source && !art.source.startsWith("http://") && !art.source.startsWith("https://") && !art.source.startsWith("image://") && !art.source.startsWith("qrc:/")
    // quantize radius fraction to 0.02 steps so resizing a window does not re-decode art every pixel
    readonly property real radiusFraction: {
        const raw = Math.min(0.5, art.radius / Math.max(1, Math.min(art.width > 0 ? art.width : art.implicitWidth, art.height > 0 ? art.height : art.implicitHeight)));
        return Math.round(raw * 50) / 50;
    }
    readonly property string resolvedSource: {
        if (!art.source) return "";
        if (art.isLocalSource && typeof artProviderReady !== "undefined" && artProviderReady) {
            return "image://art/" + (art.fillSquare ? "1" : "0") + "/" + art.radiusFraction.toFixed(2) + "/" + encodeURIComponent(art.source);
        }
        return art.source;
    }
    property bool interactive: false
    property string actionGlyph: "play"
    signal clicked(int modifiers)
    implicitWidth: 44
    implicitHeight: 44
    color: (art.fillSquare && art.isLocalSource && img.status === Image.Ready) ? "transparent" : Theme.hover
    radius: width <= 48 ? Theme.controlRadius : 12
    clip: true
    Image {
        id: img
        anchors.fill: parent
        source: art.resolvedSource
        sourceSize: Qt.size(art.decodeSize, art.decodeSize)
        fillMode: art.fillSquare ? Image.PreserveAspectCrop : Image.PreserveAspectFit
        smooth: true
        mipmap: false
        // leave QML's global pixmap cache off or scrolling a big library hoards tens of MiB of dead RGBA covers
        cache: false
        asynchronous: true
    }
    AppIcon {
        anchors.centerIn: parent
        visible: !art.source
        glyph: "music-2"
        color: Theme.text
        opacity: 0.5
    }
    Loader {
        anchors.fill: parent
        active: mouse.containsMouse && art.interactive
        sourceComponent: Rectangle {
            color: "#50000000"
            radius: art.radius
            AppIcon {
                anchors.centerIn: parent
                glyph: art.actionGlyph
                color: Theme.text
            }
        }
    }
    MouseArea {
        id: mouse
        anchors.fill: parent
        enabled: art.interactive
        hoverEnabled: true
        cursorShape: enabled ? Qt.PointingHandCursor : Qt.ArrowCursor
        onClicked: mouse => art.clicked(mouse.modifiers)
    }
}
