import AppKit
import Carbon
import IOKit
import IOKit.hidsystem

/// Makes keyboard events that carry what those of a real keyboard carry, for every key.
///
/// A key code and flags do not say everything. While Fn is held, a Mac turns ← into Home
/// before any app sees it, and Control-Home then looks the same as Fn-Control-←, the shortcut
/// for window tiling. In the event of a real keyboard the HID event is embedded, and macOS's
/// keyboard filter (IOHIDKeyboardFilter) attaches the key that was really pressed to it.
/// The functions for that are not public: without them an event is only less complete.
struct HardwareKeyEvent {
    /// HID usage page and usage of a key.
    struct Usage: Equatable {
        let page: UInt32
        let usage: UInt32
        init(_ page: UInt32, _ usage: UInt32) { (self.page, self.usage) = (page, usage) }
    }

    private let source: CGEventSource?
    /// Registry entry ID of a keyboard of this Mac: events name the one they come from.
    let senderID: UInt64?
    /// Set if this Mac has no Apple keyboard.
    private let keyboardType: Int64?

    init() {
        source = CGEventSource(stateID: .hidSystemState)
        // Posting must not hold up the keyboard at this Mac.
        source?.localEventsSuppressionInterval = 0
        senderID = Self.appleKeyboardID()
        let isANSI = Int(KBGetLayoutType(Int16(LMGetKbdType()))) == kKeyboardANSI
        keyboardType = senderID == nil && isANSI ? 91 : nil // a MacBook's own, which has Fn
    }

    func make(_ key: CGKeyCode, down: Bool) -> CGEvent? {
        let event = CGEvent(keyboardEventSource: source, virtualKey: key, keyDown: down)
        if let keyboardType { event?.setIntegerValueField(.keyboardEventKeyboardType, value: keyboardType) }
        if let senderID, let field = CGEventField(rawValue: 87) {
            event?.setIntegerValueField(field, value: Int64(bitPattern: senderID))
        }
        return event
    }

    /// Embeds the HID event. `withFn`: the key was pressed while Fn was held.
    @discardableResult
    func embed(in event: CGEvent, code: String, down: Bool, isRepeat: Bool, withFn: Bool) -> Bool {
        guard let hid = HIDFunctions.shared, let usage = Self.usage(of: code),
              let hidEvent = hid.keyboardEvent(usage, down: down, isRepeat: isRepeat, senderID: senderID) else { return false }
        defer { Unmanaged<AnyObject>.fromOpaque(hidEvent).release() }
        if withFn, let pressed = Self.pressedWithFn[code],
           let original = hid.keyboardEvent(pressed, down: down, isRepeat: isRepeat, senderID: senderID) {
            hid.append(hidEvent, original, 0)
            Unmanaged<AnyObject>.fromOpaque(original).release()
        }
        hid.embed(hidEvent, in: event)
        return true
    }

    // MARK: - Keys

    /// What a Mac turns into these keys while Fn is held.
    static let pressedWithFn: [String: Usage] = [
        "Home": Usage(7, 0x50), "End": Usage(7, 0x4F), "PageUp": Usage(7, 0x52), "PageDown": Usage(7, 0x51), // arrows
        "Delete": Usage(7, 0x2A), "NumpadEnter": Usage(7, 0x28), // Backspace, Return
    ]

    static func usage(of code: String) -> Usage? { usages[code] }

    private static let usages: [String: Usage] = {
        var map: [String: Usage] = [
            // Keys without a web name go by their virtual key code.
            "Fn": Usage(0xFF, 0x03), "MacKey131": Usage(0xFF01, 0x04), "MacKey160": Usage(0xFF01, 0x10),
            "MacKey176": Usage(0x0C, 0xCF), "MacKey177": Usage(0xFF01, 0x01), "MacKey178": Usage(0x01, 0x9B),
            "AudioVolumeUp": Usage(0x0C, 0xE9), "AudioVolumeDown": Usage(0x0C, 0xEA), "AudioVolumeMute": Usage(0x0C, 0xE2),
        ]
        /// Keys with consecutive usages on the keyboard page. An empty name skips one.
        func add(from first: UInt32, _ codes: String) {
            for (offset, code) in codes.split(separator: ",", omittingEmptySubsequences: false).enumerated() {
                for name in code.split(separator: "|") { map[String(name)] = Usage(7, first + UInt32(offset)) }
            }
        }
        add(from: 0x04, "ABCDEFGHIJKLMNOPQRSTUVWXYZ".map { "Key\($0)" }.joined(separator: ","))
        add(from: 0x1E, "Digit1,Digit2,Digit3,Digit4,Digit5,Digit6,Digit7,Digit8,Digit9,Digit0")
        add(from: 0x28, "Enter,Escape,Backspace,Tab,Space,Minus,Equal,BracketLeft,BracketRight,Backslash,IntlHash")
        add(from: 0x33, "Semicolon,Quote,Backquote,Comma,Period,Slash,CapsLock,F1,F2,F3,F4,F5,F6,F7,F8,F9,F10,F11,F12")
        add(from: 0x49, "Insert|Help,Home,PageUp,Delete,End,PageDown,ArrowRight,ArrowLeft,ArrowDown,ArrowUp")
        add(from: 0x53, "NumLock,NumpadDivide,NumpadMultiply,NumpadSubtract,NumpadAdd,NumpadEnter")
        add(from: 0x59, "Numpad1,Numpad2,Numpad3,Numpad4,Numpad5,Numpad6,Numpad7,Numpad8,Numpad9,Numpad0,NumpadDecimal")
        add(from: 0x64, "IntlBackslash,ContextMenu,,NumpadEqual,F13,F14,F15,F16,F17,F18,F19,F20")
        add(from: 0x85, "NumpadComma,,IntlRo,,IntlYen")
        add(from: 0x90, "Lang1,Lang2")
        add(from: 0xE0, "ControlLeft,ShiftLeft,AltLeft,MetaLeft,ControlRight,ShiftRight,AltRight,MetaRight")
        return map
    }()

    // MARK: - This Mac's keyboard

    private static func appleKeyboardID() -> UInt64? {
        var iterator: io_iterator_t = 0
        guard IOServiceGetMatchingServices(kIOMainPortDefault, IOServiceMatching("IOHIDEventService"), &iterator) == KERN_SUCCESS else { return nil }
        defer { IOObjectRelease(iterator) }
        while case let service = IOIteratorNext(iterator), service != 0 {
            defer { IOObjectRelease(service) }
            func number(_ name: String) -> Int? {
                (IORegistryEntryCreateCFProperty(service, name as CFString, kCFAllocatorDefault, 0)?.takeRetainedValue() as? NSNumber)?.intValue
            }
            guard number("PrimaryUsagePage") == 1, number("PrimaryUsage") == 6,
                  [0x05AC, 0x004C].contains(number("VendorID") ?? 0) || number("Built-In") == 1 else { continue }
            var id: UInt64 = 0
            if IORegistryEntryGetRegistryEntryID(service, &id) == KERN_SUCCESS { return id }
        }
        return nil
    }

    // MARK: - Check

    /// What an event made here carries, for `cokacremote keyboard`. Nothing is posted.
    static func report() -> String {
        let maker = HardwareKeyEvent()
        var lines = ["Keyboard of this Mac: " + (maker.senderID.map { "Apple, 0x" + String($0, radix: 16) } ?? "no Apple keyboard found")]
        guard let hid = HIDFunctions.shared else {
            return (lines + ["Embedded HID event: not available on this macOS (\(HIDFunctions.missing))"]).joined(separator: "\n")
        }
        guard let event = maker.make(0x73, down: true) else { return (lines + ["No event could be made"]).joined(separator: "\n") }
        event.flags = CGEventFlags(rawValue: 0x840101)
        lines.append("Keyboard type: \(event.getIntegerValueField(.keyboardEventKeyboardType))")
        maker.embed(in: event, code: "Home", down: true, isRepeat: false, withFn: true)
        lines.append("Fn-Control-Left: " + hid.describe(event))
        // Posting sends the event to another process, as data.
        let sent = event.data.flatMap { CGEvent(withDataAllocator: kCFAllocatorDefault, data: $0) }
        lines.append("The same as data: " + (sent.map(hid.describe) ?? "unreadable"))
        return lines.joined(separator: "\n")
    }
}

/// Enters a key below the window server, through the kernel's HID system. macOS takes Force
/// Quit (Command-Option-Escape) only from there and ignores it as a posted event. Other keys
/// are not sent this way, because such an event cannot carry an embedded HID event.
enum SystemKey {
    private static let connection: io_connect_t? = {
        let service = IOServiceGetMatchingService(kIOMainPortDefault, IOServiceMatching("IOHIDSystem"))
        guard service != 0 else { return nil }
        defer { IOObjectRelease(service) }
        var connection: io_connect_t = 0
        guard IOServiceOpen(service, mach_task_self_, UInt32(kIOHIDParamConnectType), &connection) == KERN_SUCCESS else { return nil }
        return connection
    }()

    /// False if the key was not entered.
    static func post(_ key: CGKeyCode, down: Bool, flags: CGEventFlags) -> Bool {
        guard let connection else { return false }
        var data = NXEventData()
        data.key.keyCode = key
        // The HID system has not seen the modifiers, which were posted as events. It is given
        // them here (1 is kIOHIDSetGlobalEventFlags).
        return IOHIDPostEvent(connection, UInt32(down ? NX_KEYDOWN : NX_KEYUP), IOGPoint(x: 0, y: 0), &data,
                              UInt32(kNXEventDataVersion), IOOptionBits(truncatingIfNeeded: flags.rawValue), 1) == KERN_SUCCESS
    }
}

/// Functions of IOKit and SkyLight that are exported but not in a header.
private struct HIDFunctions {
    typealias Pointer = UnsafeMutableRawPointer
    typealias Create = @convention(c) (Pointer?, UInt64, UInt32, UInt32, UInt8, UInt32) -> Pointer?
    typealias SetSender = @convention(c) (Pointer, UInt64) -> Void
    typealias Append = @convention(c) (Pointer, Pointer, UInt32) -> Void
    typealias Embed = @convention(c) (Pointer, Pointer) -> Void
    typealias Copy = @convention(c) (Pointer) -> Pointer?
    typealias Children = @convention(c) (Pointer) -> Pointer?
    typealias Count = @convention(c) (Pointer) -> Int
    typealias Integer = @convention(c) (Pointer, UInt32) -> Int

    private let create: Create
    private let setSender: SetSender
    let append: Append
    private let setHIDEvent: Embed
    private let retainCount: Count
    private let copyHIDEvent: Copy?
    private let children: Children?
    private let integer: Integer?

    static let shared = HIDFunctions()
    static var missing: String {
        ["IOHIDEventCreateKeyboardEvent", "IOHIDEventSetSenderID", "IOHIDEventAppendEvent", "SLEventSetIOHIDEvent"]
            .filter { symbol([$0]) == nil }.joined(separator: ", ")
    }

    private static let skyLight = dlopen("/System/Library/PrivateFrameworks/SkyLight.framework/SkyLight", RTLD_LAZY)

    private static func symbol(_ names: [String]) -> Pointer? {
        for name in names {
            if let found = skyLight.flatMap({ dlsym($0, name) }) ?? dlsym(UnsafeMutableRawPointer(bitPattern: -2), name) { return found } // RTLD_DEFAULT
        }
        return nil
    }

    private init?() {
        guard let create = Self.symbol(["IOHIDEventCreateKeyboardEvent"]),
              let setSender = Self.symbol(["IOHIDEventSetSenderID"]),
              let append = Self.symbol(["IOHIDEventAppendEvent"]),
              let embed = Self.symbol(["SLEventSetIOHIDEvent", "CGEventSetIOHIDEvent"]),
              let count = Self.symbol(["CFGetRetainCount"]) else { return nil }
        retainCount = unsafeBitCast(count, to: Count.self)
        self.create = unsafeBitCast(create, to: Create.self)
        self.setSender = unsafeBitCast(setSender, to: SetSender.self)
        self.append = unsafeBitCast(append, to: Append.self)
        setHIDEvent = unsafeBitCast(embed, to: Embed.self)
        copyHIDEvent = Self.symbol(["SLEventCopyIOHIDEvent", "CGEventCopyIOHIDEvent"]).map { unsafeBitCast($0, to: Copy.self) }
        children = Self.symbol(["IOHIDEventGetChildren"]).map { unsafeBitCast($0, to: Children.self) }
        integer = Self.symbol(["IOHIDEventGetIntegerValue"]).map { unsafeBitCast($0, to: Integer.self) }
    }

    /// The caller releases it.
    func keyboardEvent(_ usage: HardwareKeyEvent.Usage, down: Bool, isRepeat: Bool, senderID: UInt64?) -> Pointer? {
        let event = create(nil, mach_absolute_time(), usage.page, usage.usage, down ? 1 : 0, isRepeat ? 0x10000 : 0) // kIOHIDEventOptionIsRepeat
        if let event, let senderID { setSender(event, senderID) }
        return event
    }

    func embed(_ hidEvent: Pointer, in event: CGEvent) {
        let before = retainCount(hidEvent)
        setHIDEvent(Unmanaged.passUnretained(event).toOpaque(), hidEvent)
        // The event releases it when it goes away, so it has to own it.
        if retainCount(hidEvent) <= before { _ = Unmanaged<AnyObject>.fromOpaque(hidEvent).retain() }
    }

    func describe(_ event: CGEvent) -> String {
        guard let copyHIDEvent, let integer else { return "cannot be read" }
        guard let hidEvent = copyHIDEvent(Unmanaged.passUnretained(event).toOpaque()) else { return "no HID event" }
        defer { Unmanaged<AnyObject>.fromOpaque(hidEvent).release() }
        func usage(_ event: Pointer) -> String { "0x" + String(integer(event, 0x30001), radix: 16) } // kIOHIDEventFieldKeyboardUsage
        var text = "HID event \(usage(hidEvent))"
        if let list = children?(hidEvent) {
            let array = Unmanaged<CFArray>.fromOpaque(list).takeUnretainedValue()
            for index in 0..<CFArrayGetCount(array) {
                if let child = CFArrayGetValueAtIndex(array, index) { text += ", pressed as " + usage(Pointer(mutating: child)) }
            }
        }
        return text
    }
}
