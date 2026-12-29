import AppKit

/// Turns the way to an Android device on and off.
@MainActor
enum TabletRelayDialog {
    static func show(relay: TabletRelay, peers: [TSAccess.Node], macHost: String?) async {
        NSApp.activate(ignoringOtherApps: true)
        guard let macHost else {
            // It can still be turned off.
            let on = await relay.tablet != nil
            let pressed = await ask(AppLanguage.t("tablet.noTailscale"), [AppLanguage.t("tablet.done")] + (on ? [AppLanguage.t("tablet.off")] : []))
            if pressed == 1 { await turnOff(relay) }
            return
        }
        if await relay.tablet == nil {
            guard let next = await choose(relay: relay, peers: peers) else { return }
            do { try await relay.turnOn(next, macHost: macHost) } catch { return await tell(error.localizedDescription) }
        }
        guard let tablet = await relay.tablet else { return }
        await showState(of: tablet, relay: relay, macHost: macHost)
    }

    private static func turnOff(_ relay: TabletRelay) async {
        do { try await relay.turnOff() } catch { await tell(error.localizedDescription) }
    }

    /// Asks for the device, and whether it is the one that has the certificate it shows.
    private static func choose(relay: TabletRelay, peers: [TSAccess.Node]) async -> TabletRelay.Tablet? {
        let devices = peers.compactMap { node -> (name: String, address: String)? in
            guard node.OS.lowercased() == "android", let address = node.TailscaleIPs?.first(where: { !$0.contains(":") }) else { return nil }
            return (node.DNSName.split(separator: ".").first.map(String.init) ?? address, address)
        }.sorted { $0.name < $1.name }
        guard !devices.isEmpty else { await tell(AppLanguage.t("tablet.none")); return nil }

        let list = NSPopUpButton(frame: NSRect(x: 0, y: 34, width: 300, height: 25))
        list.menu?.items = devices.map { NSMenuItem(title: "\($0.name) (\($0.address))", action: nil, keyEquivalent: "") }
        list.selectItem(at: 0)
        let label = NSTextField(labelWithString: AppLanguage.t("tablet.port"))
        label.frame = NSRect(x: 0, y: 2, width: 200, height: 20)
        let port = NSTextField(frame: NSRect(x: 210, y: 0, width: 90, height: 25))
        port.stringValue = String(TabletRelay.defaultPort)
        let fields = NSView(frame: NSRect(x: 0, y: 0, width: 300, height: 59))
        fields.subviews = [list, label, port]
        guard await ask(AppLanguage.t("tablet.choose"), [AppLanguage.t("tablet.next"), AppLanguage.t("password.cancel")], fields) == 0 else { return nil }

        let device = devices[list.indexOfSelectedItem]
        do {
            let seen = try await relay.look(at: device.address)
            let question = AppLanguage.t("tablet.compare", ["name": device.name, "fingerprint": seen.fingerprint])
            // Return does nothing here: it should not be how a stranger gets accepted.
            guard await ask(question, [AppLanguage.t("tablet.same"), AppLanguage.t("password.cancel")], returnKey: false) == 0 else { return nil }
            return TabletRelay.Tablet(name: device.name, address: device.address, key: seen.key, port: Int(port.stringValue) ?? 0)
        } catch {
            await tell((error as? TabletRelay.Trouble)?.text(device.name, korean: isKorean) ?? error.localizedDescription)
            return nil
        }
    }

    private static func showState(of tablet: TabletRelay.Tablet, relay: TabletRelay, macHost: String) async {
        let address = "https://\(macHost):\(tablet.port)"
        var lines = [AppLanguage.t("tablet.on", ["name": tablet.name, "address": address])]
        do {
            try await relay.sync(macHost: macHost)
            if try await relay.look(at: tablet.address).key != tablet.key { throw TabletRelay.Trouble.otherKey }
        } catch {
            lines.append((error as? TabletRelay.Trouble)?.text(tablet.name, korean: isKorean) ?? error.localizedDescription)
        }
        switch await ask(lines.joined(separator: "\n\n"), [AppLanguage.t("tablet.done"), AppLanguage.t("tablet.copy"), AppLanguage.t("tablet.off")]) {
        case 1:
            NSPasteboard.general.clearContents()
            NSPasteboard.general.setString(address, forType: .string)
        case 2: await turnOff(relay)
        default: break
        }
    }

    private static var isKorean: Bool { AppLanguage.shared.resolvedCode == "ko" }

    private static func tell(_ text: String) async { _ = await ask(text, [AppLanguage.t("tablet.done")]) }

    /// The number of the button that was pressed.
    private static func ask(_ text: String, _ buttons: [String], _ accessory: NSView? = nil, returnKey: Bool = true) async -> Int {
        let alert = NSAlert()
        alert.messageText = AppLanguage.t("tablet.title")
        alert.informativeText = text
        alert.accessoryView = accessory
        for title in buttons { alert.addButton(withTitle: title) }
        if !returnKey { alert.buttons[0].keyEquivalent = "" }
        return await outsideOfTasks { alert.runModal().rawValue - NSApplication.ModalResponse.alertFirstButtonReturn.rawValue }
    }

    /// A task on the main queue that waits for a click would keep everything else there from running,
    /// and with it this host.
    static func outsideOfTasks<T: Sendable>(_ body: @escaping @MainActor () -> T) async -> T {
        await withCheckedContinuation { continuation in
            RunLoop.main.perform { continuation.resume(returning: MainActor.assumeIsolated(body)) }
        }
    }
}
