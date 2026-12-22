import AppKit
import Carbon

/// Does what a real Caps Lock key does on a Mac set to "Use the Caps Lock key to switch to
/// and from ABC". macOS makes that switch from the keyboard hardware, so a posted Caps Lock
/// event never causes it.
@MainActor
enum InputSourceSwitcher {
    struct Shortcut: Equatable {
        let key: CGKeyCode
        let flags: CGEventFlags
    }

    enum Action: Equatable {
        /// Caps Lock does not switch input sources here: post it as an ordinary key.
        case none
        case press(Shortcut)
        case done
    }

    static func capsLockPressed() -> Action {
        // The daemon and the login-window host run as root, without the user's settings.
        guard getuid() != 0, capsLockSwitches else { return .none }
        guard let current = TISCopyCurrentKeyboardInputSource()?.takeRetainedValue(),
              let target = sourceToSelect(from: current) else { return .none }
        // What the Input menu does: the app being typed in makes the switch, and no key is
        // pressed. The other ways are for when that request cannot be made.
        if selectInFocusedApp(target) { return .done }
        NSLog("CokacRemote: the focused app was not reached to switch the input source")
        // Selecting a Korean, Chinese or Japanese source through TIS from a background app
        // can change the menu bar only, so macOS's own shortcut comes before it.
        if let shortcut = previousSourceShortcut() { return .press(shortcut) }
        return TISSelectInputSource(target) == noErr ? .done : .none
    }

    /// The setting, or, where it was never written, on if there is a source to switch to.
    private static var capsLockSwitches: Bool {
        if let value = UserDefaults.standard.object(forKey: "TISRomanSwitchState") as? NSNumber {
            return value.boolValue
        }
        return enabledSources().contains { !isASCIICapable($0) }
    }

    // MARK: - "Select the previous input source" shortcut

    private typealias IsEnabledFn = @convention(c) (UInt32) -> Bool
    private typealias GetValueFn = @convention(c) (
        UInt32, UnsafeMutablePointer<UInt16>, UnsafeMutablePointer<UInt16>, UnsafeMutablePointer<UInt64>
    ) -> Int32
    private static let previousSourceHotKey: UInt32 = 60

    private static func symbol<T>(_ name: String, as type: T.Type) -> T? {
        guard let pointer = dlsym(UnsafeMutableRawPointer(bitPattern: -2), name) else { return nil } // RTLD_DEFAULT
        return unsafeBitCast(pointer, to: type)
    }

    private static func previousSourceShortcut() -> Shortcut? {
        guard let isEnabled = symbol("CGSIsSymbolicHotKeyEnabled", as: IsEnabledFn.self),
              let getValue = symbol("CGSGetSymbolicHotKeyValue", as: GetValueFn.self),
              isEnabled(previousSourceHotKey) else { return nil }
        var character: UInt16 = 0
        var key: UInt16 = 0
        var modifiers: UInt64 = 0 // room for either width of the private type
        guard getValue(previousSourceHotKey, &character, &key, &modifiers) == 0 else { return nil }
        return shortcut(key: key, modifiers: UInt32(truncatingIfNeeded: modifiers))
    }

    /// Nil for a shortcut without a key or without a modifier: posting that could type.
    static func shortcut(key: UInt16, modifiers: UInt32) -> Shortcut? {
        let flags = CGEventFlags(rawValue: UInt64(modifiers))
            .intersection([.maskShift, .maskControl, .maskAlternate, .maskCommand, .maskSecondaryFn])
        guard key < 128, !flags.isEmpty else { return nil }
        return Shortcut(key: key, flags: flags)
    }

    // MARK: - Sources

    /// The non-Latin source last switched away from, to come back to.
    private static var lastOtherSource: String?

    /// From a non-Latin source to the Latin one, and back to the one used before.
    private static func sourceToSelect(from current: TISInputSource) -> TISInputSource? {
        guard isASCIICapable(current) else {
            lastOtherSource = id(of: current)
            return TISCopyCurrentASCIICapableKeyboardInputSource()?.takeRetainedValue()
        }
        let others = enabledSources().filter { !isASCIICapable($0) }
        return others.first { id(of: $0) == lastOtherSource } ?? others.first
    }

    private static func enabledSources() -> [TISInputSource] {
        let filter = [
            kTISPropertyInputSourceCategory as String: kTISCategoryKeyboardInputSource as String,
            kTISPropertyInputSourceIsSelectCapable as String: true,
        ] as [String: Any]
        guard let list = TISCreateInputSourceList(filter as CFDictionary, false)?.takeRetainedValue() else { return [] }
        return list as! [TISInputSource]
    }

    private static func isASCIICapable(_ source: TISInputSource) -> Bool {
        guard let value = TISGetInputSourceProperty(source, kTISPropertyInputSourceIsASCIICapable) else { return false }
        return CFBooleanGetValue(Unmanaged<CFBoolean>.fromOpaque(value).takeUnretainedValue())
    }

    private static func id(of source: TISInputSource) -> String? {
        guard let value = TISGetInputSourceProperty(source, kTISPropertyInputSourceID) else { return nil }
        return Unmanaged<CFString>.fromOpaque(value).takeUnretainedValue() as String
    }

    // MARK: - Request to the focused app
    //
    // Adapted from macism's TSMUtils.swift (MIT, see THIRD_PARTY_LICENSES.md). The functions
    // are private and looked up at run time; without them the caller uses another way.

    private typealias KeyFocusFn = @convention(c) (
        UnsafeMutablePointer<ProcessSerialNumber>, UnsafeMutablePointer<DarwinBoolean>
    ) -> Int32
    private typealias ProcessIDFn = @convention(c) (
        UnsafePointer<ProcessSerialNumber>, UnsafeMutablePointer<pid_t>
    ) -> OSStatus
    private typealias RemotePortFn = @convention(c) (CFAllocator?, CFString, pid_t) -> Unmanaged<CFMessagePort>?
    private typealias FlattenFn = @convention(c) (
        TISInputSource, UnsafeMutablePointer<Unmanaged<AnyObject>?>
    ) -> DarwinBoolean

    /// The app that receives key events, which is not always the frontmost one.
    private static func keyFocusPID() -> pid_t? {
        guard let keyFocus = symbol("CPSGetKeyFocusProcess", as: KeyFocusFn.self),
              let processID = symbol("GetProcessPID", as: ProcessIDFn.self) else { return nil }
        var serial = ProcessSerialNumber()
        var ignored: DarwinBoolean = false
        var pid: pid_t = -1
        guard keyFocus(&serial, &ignored) == 0, processID(&serial, &pid) == noErr, pid > 0 else { return nil }
        return pid
    }

    /// Asks the app with the keyboard to select `source`, through the port the Input menu
    /// uses. Waits for the answer, so the keys typed next go to the new source.
    private static func selectInFocusedApp(_ source: TISInputSource) -> Bool {
        guard let pid = keyFocusPID() else { return false }
        // This app itself: it cannot answer while it waits, and TIS works from the focused app.
        if pid == getpid() { return TISSelectInputSource(source) == noErr }

        guard let flatten = symbol("_CreateFlattenedInputSource", as: FlattenFn.self),
              let remotePort = symbol("CFMessagePortCreatePerProcessRemote", as: RemotePortFn.self) else { return false }
        var flattened: Unmanaged<AnyObject>?
        guard flatten(source, &flattened).boolValue, let flat = flattened?.takeRetainedValue() else { return false }
        let request = ["tsmInputSourceSelectedInpSrcKey": flat] as CFDictionary
        guard let data = CFPropertyListCreateData(nil, request, .xmlFormat_v1_0, 0, nil)?.takeRetainedValue(),
              let port = remotePort(nil, "com.apple.tsm.portname" as CFString, pid)?.takeRetainedValue() else { return false }

        let selectSource: Int32 = 7
        var reply: Unmanaged<CFData>?
        let status = CFMessagePortSendRequest(port, selectSource, data, 0.3, 0.3, CFRunLoopMode.defaultMode.rawValue, &reply)
        let answer = reply?.takeRetainedValue()
        // Delivered to a busy app, which will still act on it: switching again would undo it.
        if status == kCFMessagePortReceiveTimeout { return true }
        guard status == kCFMessagePortSuccess else { return false }
        if let answer,
           let result = CFPropertyListCreateWithData(nil, answer, 0, nil, nil)?.takeRetainedValue() as? [String: Any],
           let error = result["tsmInputModeReplyToServerErrorKey"] as? Int, error != 0 {
            return false
        }
        return true
    }
}
