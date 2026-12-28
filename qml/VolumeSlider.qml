import QtQuick
import QtQuick.Controls

AppSlider {
    id: slider
    required property var backend
    from: 0
    to: 100
    stepSize: 1
    suffix: "%"
    snapMode: Slider.SnapAlways
    onMoved: backend.volume = value
    // show actual backend volume when boosted above this slider's max in the expanded player
    ToolTip.text: Math.round(slider.pressed ? slider.value : slider.backend.volume) + "%"
    Binding {
        target: slider
        property: "value"
        value: Math.min(slider.to, slider.backend.volume)
        when: !slider.pressed
        restoreMode: Binding.RestoreNone
    }
}
