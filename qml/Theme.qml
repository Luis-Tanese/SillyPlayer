pragma Singleton
import QtQuick

QtObject {
    property var pinnedHelp: null
    readonly property bool light: app.settings.light
    readonly property string fontFamily: app.fonts.activeFamily
    readonly property real fontScale: app.fonts.fontScale
    function fs(px) { return Math.max(8, Math.round(px * fontScale)); }
    function sz(px) { return Math.round(px * Math.max(0.85, fontScale)); }
    readonly property int controlHeight: Math.max(32, Math.round(36 * Math.max(0.9, fontScale)))
    readonly property int controlRadius: 8
    readonly property int pageGap: 12
    readonly property int cardPadding: 14
    readonly property int rowHeight: Math.max(48, Math.round(56 * Math.max(0.9, fontScale)))
    readonly property int coverSize: Math.max(36, Math.round(40 * Math.min(1.35, Math.max(0.9, fontScale))))
    readonly property int titleSize: fs(20)
    readonly property int bodySize: fs(14)
    readonly property int detailSize: fs(12)
    function pageMargin(width) { return width > 700 ? 20 : 12; }

    // stop qt quick flickables from yeeting past the bounds and rubber-banding back
    // snappier deceleration keeps smooth scrolling without skating across half the library
    function tuneScroll(view) {
        const f = view && view.contentItem && view.contentItem.boundsBehavior !== undefined ? view.contentItem : view;
        if (!f || f.boundsBehavior === undefined) return;
        f.boundsBehavior = Flickable.StopAtBounds;
        f.boundsMovement = Flickable.StopAtBounds;
        f.flickDeceleration = 4500;
        f.maximumFlickVelocity = 2800;
        f.pixelAligned = true;
    }
    function resetScroll(view) {
        const f = view && view.contentItem && view.contentItem.boundsBehavior !== undefined ? view.contentItem : view;
        if (!f) return;
        if (typeof f.cancelFlick === "function") f.cancelFlick();
        if (typeof f.positionViewAtBeginning === "function") f.positionViewAtBeginning();
        else if (f.contentY !== undefined) f.contentY = f.originY || 0;
    }

    // reactive translation helper: reading i18n.revision re-evaluates bindings instantly on language switch
    function t(key, args) {
        void i18n.revision;
        return i18n.t(key, args || ({}));
    }
    readonly property var palettes: ({
        "Graphite": [
                "#181818",
                "#141414",
                "#303030",
                "#ffffff",
                "#b0b0b0",
                "#339cff",
                "#ffffff",
                "#f6f6f6",
                "#e8e8e8",
                "#0d0d0d",
                "#626262",
                "#0285ff"
        ],
        "Catppuccin": [
                "#1e1e2e",
                "#181825",
                "#313244",
                "#cdd6f4",
                "#a6adc8",
                "#cba6f7",
                "#eff1f5",
                "#e6e9ef",
                "#ccd0da",
                "#4c4f69",
                "#6c6f85",
                "#8839ef"
        ],
        "Tokyo Night": [
                "#1a1b26",
                "#16161e",
                "#292e42",
                "#c0caf5",
                "#9aa5ce",
                "#7aa2f7",
                "#e1e2e7",
                "#d5d6db",
                "#c4c8da",
                "#343b58",
                "#565a6e",
                "#34548a"
        ],
        "Nord": [
                "#2e3440",
                "#272c36",
                "#434c5e",
                "#eceff4",
                "#d8dee9",
                "#88c0d0",
                "#eceff4",
                "#e5e9f0",
                "#d8dee9",
                "#2e3440",
                "#4c566a",
                "#397789"
        ],
        "Dracula": [
                "#282a36",
                "#21222c",
                "#44475a",
                "#f8f8f2",
                "#b9b5cc",
                "#bd93f9",
                "#f5f2fa",
                "#ebe6f3",
                "#dcd4e8",
                "#282a36",
                "#615775",
                "#7543a4"
        ],
        "Gruvbox": [
                "#282828",
                "#1d2021",
                "#3c3836",
                "#ebdbb2",
                "#bdae93",
                "#d8a657",
                "#fbf1c7",
                "#f2e5bc",
                "#ebdbb2",
                "#3c3836",
                "#665c54",
                "#9d5b16"
        ],
        "One Dark": [
                "#282c34",
                "#21252b",
                "#3e4451",
                "#abb2bf",
                "#9da5b4",
                "#61afef",
                "#fafafa",
                "#f0f0f0",
                "#dedede",
                "#383a42",
                "#626772",
                "#286caa"
        ],
        "Solarized": [
                "#002b36",
                "#00212b",
                "#073642",
                "#eee8d5",
                "#93a1a1",
                "#2aa198",
                "#fdf6e3",
                "#eee8d5",
                "#ddd6c1",
                "#586e75",
                "#657b83",
                "#167d77"
        ],
        "1337": [
                "#000000",
                "#101010",
                "#303030",
                "#ffffff",
                "#b0b0b0",
                "#ffe000",
                "#ffffff",
                "#f6f8fa",
                "#e5e9ef",
                "#24292e",
                "#586069",
                "#0366d6"
        ],
        "ANSI": [
                "#202020",
                "#181818",
                "#404040",
                "#e0e0e0",
                "#a0a0a0",
                "#55aaff",
                "#ffffff",
                "#f6f8fa",
                "#e5e9ef",
                "#24292e",
                "#586069",
                "#0366d6"
        ],
        "Base16": [
                "#181818",
                "#101010",
                "#383838",
                "#d8d8d8",
                "#a0a0a0",
                "#7cafc2",
                "#ffffff",
                "#f6f8fa",
                "#e5e9ef",
                "#24292e",
                "#586069",
                "#0366d6"
        ],
        "Base16 256": [
                "#181818",
                "#101010",
                "#383838",
                "#d8d8d8",
                "#a0a0a0",
                "#ab4642",
                "#ffffff",
                "#f6f8fa",
                "#e5e9ef",
                "#24292e",
                "#586069",
                "#0366d6"
        ],
        "Base16 Eighties": [
                "#2d2d2d",
                "#262626",
                "#515151",
                "#d3d0c8",
                "#a09f93",
                "#f99157",
                "#ffffff",
                "#f6f8fa",
                "#e5e9ef",
                "#24292e",
                "#586069",
                "#0366d6"
        ],
        "Base16 Mocha": [
                "#3b3228",
                "#302820",
                "#645240",
                "#d0c8c6",
                "#b8a99a",
                "#a89bb9",
                "#ffffff",
                "#f6f8fa",
                "#e5e9ef",
                "#24292e",
                "#586069",
                "#0366d6"
        ],
        "Base16 Ocean": [
                "#2b303b",
                "#232833",
                "#4f5b66",
                "#c0c5ce",
                "#a7adba",
                "#8fa1b3",
                "#ffffff",
                "#f6f8fa",
                "#e5e9ef",
                "#24292e",
                "#586069",
                "#0366d6"
        ],
        "Catppuccin Frapp\u00e9": [
                "#303446",
                "#292c3c",
                "#414559",
                "#c6d0f5",
                "#a5adce",
                "#ca9ee6",
                "#ffffff",
                "#f6f8fa",
                "#e5e9ef",
                "#24292e",
                "#586069",
                "#0366d6"
        ],
        "Catppuccin Macchiato": [
                "#24273a",
                "#1e2030",
                "#363a4f",
                "#cad3f5",
                "#a5adcb",
                "#c6a0f6",
                "#ffffff",
                "#f6f8fa",
                "#e5e9ef",
                "#24292e",
                "#586069",
                "#0366d6"
        ],
        "Coldark": [
                "#111b27",
                "#0b141f",
                "#213043",
                "#e3eaf2",
                "#8da1b9",
                "#66b3ff",
                "#ffffff",
                "#f6f8fa",
                "#e5e9ef",
                "#24292e",
                "#586069",
                "#0366d6"
        ],
        "Dark Neon": [
                "#000000",
                "#111111",
                "#282828",
                "#e0e0e0",
                "#a0a0a0",
                "#ff66cc",
                "#ffffff",
                "#f6f8fa",
                "#e5e9ef",
                "#24292e",
                "#586069",
                "#0366d6"
        ],
        "GitHub": [
                "#24292e",
                "#1b1f23",
                "#444d56",
                "#e1e4e8",
                "#959da5",
                "#79b8ff",
                "#ffffff",
                "#f6f8fa",
                "#e5e9ef",
                "#24292e",
                "#586069",
                "#0366d6"
        ],
        "Inspired GitHub": [
                "#24292e",
                "#1b1f23",
                "#444d56",
                "#e1e4e8",
                "#959da5",
                "#85e89d",
                "#ffffff",
                "#f6f8fa",
                "#e5e9ef",
                "#24292e",
                "#586069",
                "#0366d6"
        ],
        "Monokai Extended": [
                "#272822",
                "#1e1f1c",
                "#49483e",
                "#f8f8f2",
                "#a6a69c",
                "#a6e22e",
                "#ffffff",
                "#f6f8fa",
                "#e5e9ef",
                "#24292e",
                "#586069",
                "#0366d6"
        ],
        "Monokai Extended Bright": [
                "#272822",
                "#1e1f1c",
                "#49483e",
                "#f8f8f2",
                "#a6a69c",
                "#66d9ef",
                "#ffffff",
                "#f6f8fa",
                "#e5e9ef",
                "#24292e",
                "#586069",
                "#0366d6"
        ],
        "Monokai Extended Origin": [
                "#272822",
                "#1e1f1c",
                "#49483e",
                "#f8f8f2",
                "#a6a69c",
                "#f92672",
                "#ffffff",
                "#f6f8fa",
                "#e5e9ef",
                "#24292e",
                "#586069",
                "#0366d6"
        ],
        "One Half": [
                "#282c34",
                "#21252b",
                "#3e4451",
                "#dcdfe4",
                "#a0a7b4",
                "#61afef",
                "#ffffff",
                "#f6f8fa",
                "#e5e9ef",
                "#24292e",
                "#586069",
                "#0366d6"
        ],
        "Sublime Snazzy": [
                "#282a36",
                "#222430",
                "#44475a",
                "#eff0eb",
                "#a5a6ac",
                "#ff6ac1",
                "#ffffff",
                "#f6f8fa",
                "#e5e9ef",
                "#24292e",
                "#586069",
                "#0366d6"
        ],
        "Two Dark": [
                "#282c34",
                "#21252b",
                "#3e4451",
                "#abb2bf",
                "#9da5b4",
                "#c678dd",
                "#ffffff",
                "#f6f8fa",
                "#e5e9ef",
                "#24292e",
                "#586069",
                "#0366d6"
        ],
        "Zenburn": [
                "#3f3f3f",
                "#333333",
                "#505050",
                "#dcdccc",
                "#b0b09b",
                "#f0dfaf",
                "#ffffff",
                "#f6f8fa",
                "#e5e9ef",
                "#24292e",
                "#586069",
                "#0366d6"
        ]
    })
    // old duplicate palette names map back here so nobody loses their saved theme
    readonly property var paletteAliases: ({
        "Catppuccin Latte": "Catppuccin",
        "Catppuccin Mocha": "Catppuccin",
        "Base16 Ocean Light": "Base16 Ocean",
        "Coldark Cold": "Coldark",
        "Coldark Dark": "Coldark",
        "Gruvbox Dark": "Gruvbox",
        "Gruvbox Light": "Gruvbox",
        "Monokai Extended Light": "Monokai Extended",
        "One Half Dark": "One Half",
        "One Half Light": "One Half",
        "Solarized Dark": "Solarized",
        "Solarized Light": "Solarized"
    })
    function canonicalPalette(name) {
        const mapped = paletteAliases[name] || name;
        return palettes[mapped] ? mapped : "Catppuccin";
    }
    readonly property var p: palettes[canonicalPalette(app.settings.palette)] || palettes.Catppuccin
    readonly property int offset: light ? 6 : 0
    readonly property color bg: p[offset]
    readonly property color base: p[offset + 1]
    readonly property color hover: p[offset + 2]
    readonly property color text: p[offset + 3]
    readonly property color muted: p[offset + 4]
    readonly property color accent: p[offset + 5]
    readonly property color surface: Qt.tint(bg, Qt.alpha(text, light ? 0.025 : 0.035))
    readonly property color separator: Qt.alpha(muted, light ? 0.22 : 0.14)
    readonly property color rail: Qt.tint(bg, Qt.alpha(muted, light ? 0.28 : 0.22))
    readonly property color danger: light ? "#b12b48" : "#f38ba8"
}
