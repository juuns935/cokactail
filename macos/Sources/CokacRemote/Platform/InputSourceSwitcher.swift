import AppKit
import Carbon

/// Does what a real Caps Lock key does on a Mac set to "Use the Caps Lock key to switch to
/// and from ABC". macOS makes that switch from the keyboard hardware, so a posted Caps Lock
/// event never causes it.
///
/// Does the same for the Korean/English key ("Lang1") of the connecting device's keyboard,
/// whatever that setting says. macOS has no such key.
@MainActor
enum InputSourceSwitcher {
    /// False if the key does not switch input sources here: it is then an ordinary key.
    /// Otherwise `done` is called once, when the switch was made or given up.
    static func keyPressed(_ code: String, done: @escaping @MainActor () -> Void) -> Bool {
        guard let current = TISCopyCurrentKeyboardInputSource()?.takeRetainedValue(),
              let target = sourceToSelect(code, from: current) else { return false }
        // This app itself: TIS works from the focused app.
        let pid = keyFocusPID()
        if pid != getpid() {
            // What the Input menu does: the app being typed in makes the switch.
            if let pid, let message = request(toSelect: target) {
                Task {
                    if await !send(message, to: pid) { _ = selectDirectly(target) }
                    done()
                }
                return true
            }
            return selectDirectly(target, done)
        }
        guard TISSelectInputSource(target) == noErr else { return false }
        done()
        return true
    }

    /// From a background app this can change the menu bar only, so it comes second.
    private static func selectDirectly(_ target: TISInputSource, _ done: @MainActor () -> Void = {}) -> Bool {
        NSLog("CokacRemote: the focused app was not reached to switch the input source")
        guard TISSelectInputSource(target) == noErr else { return false }
        done()
        return true
    }

    /// The setting, or, where it was never written, on if there is a source to switch to.
    private static var capsLockSwitches: Bool {
        if let value = UserDefaults.standard.object(forKey: "TISRomanSwitchState") as? NSNumber {
            return value.boolValue
        }
        return enabledSources().contains { !isASCIICapable($0) }
    }

    /// Whether Lang1 is the Korean/English key here. A Japanese keyboard has its Kana key
    /// there, which macOS knows.
    static var hasKoreanEnglishKey: Bool { hasKoreanEnglishKey(languages: enabledSources().compactMap(language(of:))) }

    nonisolated static func hasKoreanEnglishKey(languages: [String]) -> Bool {
        languages.contains("ko") && !languages.contains("ja")
    }

    // MARK: - Sources

    /// The non-Latin source last switched away from, to come back to.
    private static var lastOtherSource: String?

    private static func sourceToSelect(_ code: String, from current: TISInputSource) -> TISInputSource? {
        let sources = enabledSources()
        let target = target(
            of: code, from: source(current), among: sources.map(source), capsLockSwitches: capsLockSwitches, last: lastOtherSource)
        guard case .other(let id)? = target else {
            guard target == .latin else { return nil }
            lastOtherSource = id(of: current)
            return TISCopyCurrentASCIICapableKeyboardInputSource()?.takeRetainedValue()
        }
        return sources.first { self.id(of: $0) == id }
    }

    struct Source {
        let id: String?, isLatin: Bool, language: String?
    }

    enum Target: Equatable {
        case latin, other(String?)
    }

    /// From a non-Latin source to the Latin one, and back to the one used before. Nil if the key
    /// does not switch input sources here.
    nonisolated static func target(
        of code: String, from current: Source, among sources: [Source], capsLockSwitches: Bool, last: String?
    ) -> Target? {
        let korean = code == "Lang1"
        guard korean ? hasKoreanEnglishKey(languages: sources.compactMap(\.language)) : capsLockSwitches else { return nil }
        guard current.isLatin else { return .latin }
        let others = sources.filter { !$0.isLatin && (!korean || $0.language == "ko") }
        return (others.first { $0.id == last } ?? others.first).map { .other($0.id) }
    }

    static func source(_ source: TISInputSource) -> Source {
        Source(id: id(of: source), isLatin: isASCIICapable(source), language: language(of: source))
    }

    private static func enabledSources() -> [TISInputSource] {
        let filter = [
            kTISPropertyInputSourceCategory as String: kTISCategoryKeyboardInputSource as String,
            kTISPropertyInputSourceIsSelectCapable as String: true,
        ] as [String: Any]
        guard let list = TISCreateInputSourceList(filter as CFDictionary, false)?.takeRetainedValue() else { return [] }
        return list as! [TISInputSource]
    }

    nonisolated static func isASCIICapable(_ source: TISInputSource) -> Bool {
        guard let value = TISGetInputSourceProperty(source, kTISPropertyInputSourceIsASCIICapable) else { return false }
        return CFBooleanGetValue(Unmanaged<CFBoolean>.fromOpaque(value).takeUnretainedValue())
    }

    /// The language a source is meant for, such as "ko".
    private static func language(of source: TISInputSource) -> String? {
        guard let value = TISGetInputSourceProperty(source, kTISPropertyInputSourceLanguages) else { return nil }
        return (Unmanaged<CFArray>.fromOpaque(value).takeUnretainedValue() as? [String])?.first
    }

    private static func id(of source: TISInputSource) -> String? {
        guard let value = TISGetInputSourceProperty(source, kTISPropertyInputSourceID) else { return nil }
        return Unmanaged<CFString>.fromOpaque(value).takeUnretainedValue() as String
    }

    // MARK: - Request to the focused app
    //
    // Adapted from macism's TSMUtils.swift (MIT, see THIRD_PARTY_LICENSES.md). The functions
    // are private and looked up at run time; without them the caller uses another way.

    nonisolated private static func symbol<T>(_ name: String, as type: T.Type) -> T? {
        guard let pointer = dlsym(UnsafeMutableRawPointer(bitPattern: -2), name) else { return nil } // RTLD_DEFAULT
        return unsafeBitCast(pointer, to: type)
    }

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

    /// The request that makes an app select `source`.
    private static func request(toSelect source: TISInputSource) -> Data? {
        guard let flatten = symbol("_CreateFlattenedInputSource", as: FlattenFn.self) else { return nil }
        var flattened: Unmanaged<AnyObject>?
        guard flatten(source, &flattened).boolValue, let flat = flattened?.takeRetainedValue() else { return nil }
        let request = ["tsmInputSourceSelectedInpSrcKey": flat] as CFDictionary
        return CFPropertyListCreateData(nil, request, .xmlFormat_v1_0, 0, nil)?.takeRetainedValue() as Data?
    }

    nonisolated private static let queue = DispatchQueue(label: "com.cokacdir.cokacremote.input-source", qos: .userInteractive)

    /// Sends it through the port the Input menu uses and waits for the answer, off the main
    /// thread: an app that hangs takes until the time limits.
    nonisolated private static func send(_ request: Data, to pid: pid_t) async -> Bool {
        await withCheckedContinuation { continuation in
            queue.async { continuation.resume(returning: sendAndWait(request, to: pid)) }
        }
    }

    nonisolated private static func sendAndWait(_ request: Data, to pid: pid_t) -> Bool {
        guard let remotePort = symbol("CFMessagePortCreatePerProcessRemote", as: RemotePortFn.self),
              let port = remotePort(nil, "com.apple.tsm.portname" as CFString, pid)?.takeRetainedValue() else { return false }

        let selectSource: Int32 = 7
        var reply: Unmanaged<CFData>?
        let status = CFMessagePortSendRequest(port, selectSource, request as CFData, 0.3, 0.3, CFRunLoopMode.defaultMode.rawValue, &reply)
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
