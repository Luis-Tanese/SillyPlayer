import QtQuick
import QtQuick.Controls

ComboBox {
    id: control
    implicitHeight: Theme.controlHeight
    implicitWidth: Math.max(150, implicitContentWidth + 56)
    leftPadding: 12
    rightPadding: 34
    font.pixelSize: Theme.fs(13)
    background: Rectangle {
        radius: Theme.controlRadius
        color: control.down ? Theme.hover : Theme.surface
        border.width: 1
        border.color: control.visualFocus ? Theme.accent : Theme.separator
    }
    contentItem: Text {
        text: control.displayText
        color: control.enabled ? Theme.text : Theme.muted
        font: control.font
        verticalAlignment: Text.AlignVCenter
        elide: Text.ElideRight
    }
    indicator: AppIcon {
        glyph: "chevron-down"
        x: control.width - width - 11
        y: (control.height - height) / 2
        width: 15
        height: 15
    }
    delegate: ItemDelegate {
        id: option
        objectName: "comboOption"
        required property int index
        width: control.popup ? control.popup.availableWidth : Math.max(control.width - 12, 168)
        implicitHeight: Math.max(38, Theme.controlHeight + 2)
        text: control.textAt(index)
        highlighted: control.highlightedIndex === index
        contentItem: Text {
            objectName: "comboOptionText"
            text: option.text
            color: Theme.text
            font: control.font
            verticalAlignment: Text.AlignVCenter
            elide: Text.ElideRight
        }
        background: Rectangle {
            radius: 5
            color: option.highlighted ? Theme.hover : "transparent"
        }
    }
    popup: Popup {
        y: control.height + 5
        width: Math.max(control.width, 180)
        margins: 6
        implicitHeight: Math.min(contentItem.implicitHeight + 12, 310)
        padding: 6
        // exclude parent from outside-press close so clicking the combo a second time closes instead of bouncing back open
        closePolicy: Popup.CloseOnEscape | Popup.CloseOnPressOutsideParent
        contentItem: ListView {
            clip: true
            implicitHeight: contentHeight
            Component.onCompleted: Theme.tuneScroll(this)
            model: control.popup && control.popup.visible ? control.delegateModel : null
            currentIndex: control.highlightedIndex
            ScrollIndicator.vertical: ScrollIndicator {
            }
        }
        background: Rectangle {
            color: Theme.surface
            radius: Theme.controlRadius
            border.color: Theme.separator
        }
    }
}
