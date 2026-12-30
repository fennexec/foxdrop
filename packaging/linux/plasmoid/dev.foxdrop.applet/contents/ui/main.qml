/*
 * FoxDrop widget for KDE Plasma 6 (panel or system tray), built like Plasma's own Bluetooth/Network widgets:
 * heading with the master switch (off = nothing FoxDrop runs), paired devices as expandable list items
 * (Send… / Receive / Remove), placeholders when off or empty, and files dropped on the icon are sent.
 * Everything goes through the `foxdrop` command; all colours and spacing come from the Plasma theme.
 */
import QtQuick
import QtQuick.Layouts
import QtQuick.Controls as QQC2
import org.kde.plasma.plasmoid
import org.kde.plasma.core as PlasmaCore
import org.kde.plasma.components as PlasmaComponents3
import org.kde.plasma.extras as PlasmaExtras
import org.kde.plasma.plasma5support as P5Support
import org.kde.kirigami as Kirigami

PlasmoidItem {
    id: root

    property bool foxOn: false
    property bool receiving: false
    property bool loaded: false
    property string pcName: ""
    property string downloadDir: ""
    property var devices: []
    property bool switching: false
    property var confirmRemove: null       // the device waiting for "Remove?" confirmation
    property string message: ""            // result of the last removal
    property int messageType: Kirigami.MessageType.Information

    Plasmoid.icon: "foxdrop-symbolic"
    // in the system tray: shown while on, tucked into the overflow while off
    Plasmoid.status: foxOn ? PlasmaCore.Types.ActiveStatus : PlasmaCore.Types.PassiveStatus
    toolTipMainText: "FoxDrop"
    toolTipSubText: !foxOn ? "Off"
                  : receiving ? (devices.length === 1 ? "On · 1 paired device" : "On · " + devices.length + " paired devices")
                  : "On (receiver not running)"

    Plasmoid.contextualActions: [
        PlasmaCore.Action {
            text: "Pair a Phone…"
            icon.name: "list-add"
            enabled: root.foxOn
            onTriggered: root.run("foxdrop-pair-window")
        },
        PlasmaCore.Action {
            text: "Open Received Files"
            icon.name: "folder-download"
            enabled: root.downloadDir !== ""
            onTriggered: root.openDownloads()
        }
    ]

    // ---- running commands
    function quote(s) { return "'" + String(s).replace(/'/g, "'\\''") + "'" }
    function run(cmd) { runner.connectSource("setsid -f sh -c " + quote(cmd) + " >/dev/null 2>&1") }
    function refresh() { poller.connectSource("foxdrop status --json") }
    function openDownloads() { run("mkdir -p " + quote(downloadDir) + " && xdg-open " + quote(downloadDir)) }

    P5Support.DataSource {
        id: runner
        engine: "executable"
        onNewData: (source, data) => disconnectSource(source)
    }
    P5Support.DataSource {
        id: poller
        engine: "executable"
        onNewData: (source, data) => {
            disconnectSource(source)
            try {
                const st = JSON.parse(data["stdout"])
                if (!root.switching) root.foxOn = st.enabled      // while switching, keep showing the requested state
                root.receiving = st.receiving
                root.pcName = st.name
                root.downloadDir = st.download_dir
                root.devices = st.devices
            } catch (e) {
                root.devices = []
                root.foxOn = false
            }
            root.loaded = true
        }
    }
    P5Support.DataSource {          // `foxdrop unpair`: its one-line result becomes the inline message
        id: unpairer
        engine: "executable"
        onNewData: (source, data) => {
            disconnectSource(source)
            const out = (data["stdout"] || "").trim(), err = (data["stderr"] || "").trim()
            root.messageType = data["exit code"] !== 0 ? Kirigami.MessageType.Error
                             : out.indexOf("on both devices") >= 0 ? Kirigami.MessageType.Positive
                             : Kirigami.MessageType.Information
            root.message = out !== "" ? out : (err !== "" ? err : "Done.")
            root.refresh()
        }
    }

    Timer {
        interval: root.expanded ? 3000 : 30000
        running: true; repeat: true; triggeredOnStart: true
        onTriggered: root.refresh()
    }
    Timer { id: settle; interval: 2500; onTriggered: { root.switching = false; root.refresh() } }

    function setOn(on) {
        switching = true
        foxOn = on
        run("foxdrop-switch " + (on ? "on" : "off"))
        settle.restart()
    }
    function send(dev) { expanded = false; run("foxdrop send --pick --notify " + quote(dev.id)) }
    function receive(dev) { run("foxdrop link --notify " + quote(dev.id)) }
    function remove(dev) {
        confirmRemove = null
        message = ""
        unpairer.connectSource("foxdrop unpair " + quote(dev.id))
    }

    function sendUrls(urls) {
        let files = []
        for (let i = 0; i < urls.length; ++i) {
            const u = String(urls[i])
            if (u.startsWith("file://"))
                files.push(quote(decodeURIComponent(u.substring(7))))
        }
        if (files.length > 0)
            run("foxdrop send --notify ask " + files.join(" "))
    }

    // ---- panel / tray icon: click opens the popup, files dropped on it are sent
    compactRepresentation: MouseArea {
        id: compact
        property bool dragging: false
        hoverEnabled: true
        acceptedButtons: Qt.LeftButton
        onClicked: root.expanded = !root.expanded

        Kirigami.Icon {
            anchors.fill: parent
            source: "foxdrop-symbolic"
            active: compact.containsMouse || compact.dragging
            opacity: root.foxOn ? 1.0 : 0.5
        }
        DropArea {
            anchors.fill: parent
            enabled: root.foxOn
            onEntered: drag => { compact.dragging = drag.hasUrls }
            onExited: compact.dragging = false
            onDropped: drop => {
                compact.dragging = false
                if (drop.hasUrls) {
                    root.sendUrls(drop.urls)
                    drop.acceptProposedAction()
                }
            }
        }
    }

    // ---- popup
    fullRepresentation: PlasmaExtras.Representation {
        Layout.minimumWidth: Kirigami.Units.gridUnit * 20
        Layout.minimumHeight: Kirigami.Units.gridUnit * 16
        Layout.preferredWidth: Kirigami.Units.gridUnit * 22
        Layout.preferredHeight: Kirigami.Units.gridUnit * 22
        collapseMarginsHint: true

        header: PlasmaExtras.PlasmoidHeading {
            RowLayout {
                anchors.fill: parent
                spacing: Kirigami.Units.smallSpacing

                PlasmaComponents3.Switch {
                    text: root.switching ? (root.foxOn ? "Starting…" : "Turning off…") : "FoxDrop"
                    checked: root.foxOn
                    enabled: !root.switching
                    onToggled: root.setOn(checked)
                }
                Item { Layout.fillWidth: true }
                PlasmaComponents3.ToolButton {
                    icon.name: "list-add"
                    text: "Pair…"
                    display: PlasmaComponents3.AbstractButton.IconOnly
                    enabled: root.foxOn
                    onClicked: { root.expanded = false; root.run("foxdrop-pair-window") }
                    PlasmaComponents3.ToolTip { text: "Pair a phone or computer" }
                }
                PlasmaComponents3.ToolButton {
                    icon.name: "folder-download"
                    text: "Received files"
                    display: PlasmaComponents3.AbstractButton.IconOnly
                    enabled: root.downloadDir !== ""
                    onClicked: { root.expanded = false; root.openDownloads() }
                    PlasmaComponents3.ToolTip { text: "Open the folder received files land in" }
                }
            }
        }

        ColumnLayout {
            anchors.fill: parent
            spacing: 0

            Kirigami.InlineMessage {
                Layout.fillWidth: true
                Layout.margins: Kirigami.Units.smallSpacing
                visible: root.confirmRemove !== null
                type: Kirigami.MessageType.Warning
                text: root.confirmRemove === null ? ""
                    : "Remove " + root.confirmRemove.name + "? It can then no longer send to this computer. If it's reachable, it forgets this computer too."
                actions: [
                    Kirigami.Action {
                        text: "Remove"
                        icon.name: "list-remove"
                        onTriggered: root.remove(root.confirmRemove)
                    },
                    Kirigami.Action {
                        text: "Cancel"
                        icon.name: "dialog-cancel"
                        onTriggered: root.confirmRemove = null
                    }
                ]
            }
            Kirigami.InlineMessage {
                Layout.fillWidth: true
                Layout.margins: Kirigami.Units.smallSpacing
                visible: root.message !== "" && root.confirmRemove === null
                type: root.messageType
                text: root.message
                showCloseButton: true
                onVisibleChanged: if (!visible) root.message = ""
            }

            PlasmaComponents3.ScrollView {
                Layout.fillWidth: true
                Layout.fillHeight: true
                PlasmaComponents3.ScrollBar.horizontal.policy: PlasmaComponents3.ScrollBar.AlwaysOff

                contentItem: ListView {
                    id: list
                    model: root.foxOn ? root.devices : []
                    currentIndex: -1
                    boundsBehavior: Flickable.StopAtBounds
                    highlight: PlasmaExtras.Highlight {}
                    highlightMoveDuration: 0
                    highlightResizeDuration: 0
                    topMargin: Kirigami.Units.smallSpacing
                    bottomMargin: Kirigami.Units.smallSpacing
                    leftMargin: Kirigami.Units.smallSpacing
                    rightMargin: Kirigami.Units.smallSpacing
                    spacing: Kirigami.Units.smallSpacing

                    delegate: PlasmaExtras.ExpandableListItem {
                        id: item
                        required property var modelData
                        icon: "smartphone"
                        title: modelData.name
                        subtitle: "Paired · " + modelData.id.slice(0, 8)
                        defaultActionButtonAction: QQC2.Action {
                            icon.name: "document-send"
                            text: "Send…"
                            onTriggered: root.send(item.modelData)
                        }
                        contextualActions: [
                            QQC2.Action {
                                icon.name: "network-wireless"
                                text: "Receive (Wi-Fi Direct, 2 min)"
                                onTriggered: root.receive(item.modelData)
                            },
                            QQC2.Action {
                                icon.name: "list-remove"
                                text: "Remove…"
                                onTriggered: root.confirmRemove = item.modelData
                            }
                        ]
                    }

                    PlasmaExtras.PlaceholderMessage {
                        anchors.centerIn: parent
                        width: parent.width - Kirigami.Units.gridUnit * 4
                        visible: root.loaded && (!root.foxOn || root.devices.length === 0)
                        iconName: "foxdrop-symbolic"
                        text: root.foxOn ? "No paired devices" : "FoxDrop is off"
                        explanation: root.foxOn
                            ? "Pair your phone once; afterwards drop files on the FoxDrop icon to send them."
                            : "Nothing runs while it's off: no listening, sending or Wi-Fi Direct."
                        helpfulAction: QQC2.Action {
                            icon.name: root.foxOn ? "list-add" : ""
                            text: root.foxOn ? "Pair a Phone…" : "Turn On"
                            onTriggered: root.foxOn ? root.run("foxdrop-pair-window") : root.setOn(true)
                        }
                    }
                }
            }

            PlasmaComponents3.Label {
                Layout.fillWidth: true
                Layout.margins: Kirigami.Units.smallSpacing
                visible: root.foxOn && root.devices.length > 0
                text: "This computer: " + root.pcName + " · drop files on the FoxDrop icon to send"
                textFormat: Text.PlainText
                elide: Text.ElideRight
                horizontalAlignment: Text.AlignHCenter
                font: Kirigami.Theme.smallFont
                opacity: 0.7
            }
        }
    }
}
