import AppKit
import IOKit
import IOKit.hidsystem

/// Embeds in a keyboard event the HID event that one from a real keyboard has, for every key.
///
/// A key code and flags do not say everything. While Fn is held, a Mac turns ← into Home
/// before any app sees it, and Control-Home then looks the same as Fn-Control-←, the shortcut
/// for window tiling. macOS's keyboard filter (IOHIDKeyboardFilter) attaches the key that was
/// really pressed to the embedded HID event. The functions for that are not public: without
/// them the event is posted without one.
enum HardwareKeyEvent {
    /// HID usage page and usage of a key.
    struct Usage: Equatable {
        let page: UInt32
        let usage: UInt32
        init(_ page: UInt32, _ usage: UInt32) { (self.page, self.usage) = (page, usage) }
    }

    /// `withFn`: the key was pressed while Fn was held.
    static func embed(in event: CGEvent, code: String, down: Bool, isRepeat: Bool, withFn: Bool) {
        guard let hid = HIDFunctions.shared, let usage = usage(of: code),
              let hidEvent = hid.keyboardEvent(usage, down: down, isRepeat: isRepeat) else { return }
        defer { hid.release(hidEvent) }
        if withFn, let pressed = pressedWithFn[code],
           let original = hid.keyboardEvent(pressed, down: down, isRepeat: isRepeat) {
            hid.append(hidEvent, original, 0) // retains it
            hid.release(original)
        }
        hid.embed(Unmanaged.passUnretained(event).toOpaque(), hidEvent) // the event keeps a copy
    }

    /// What a Mac turns into these keys while Fn is held.
    private static let pressedWithFn: [String: Usage] = [
        "Home": Usage(7, 0x50), "End": Usage(7, 0x4F), "PageUp": Usage(7, 0x52), "PageDown": Usage(7, 0x51), // arrows
        "Delete": Usage(7, 0x2A), "NumpadEnter": Usage(7, 0x28), // Backspace, Return
    ]

    static func usage(of code: String) -> Usage? { usages[code] }

    private static let usages: [String: Usage] = {
        var map = ["Fn": Usage(0xFF, 0x03)]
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
        add(from: 0x90, "Lang1|KanaMode|Convert,Lang2|NonConvert")
        add(from: 0xE0, "ControlLeft,ShiftLeft,AltLeft,MetaLeft,ControlRight,ShiftRight,AltRight,MetaRight")
        return map
    }()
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
    typealias Append = @convention(c) (Pointer, Pointer, UInt32) -> Void
    typealias Embed = @convention(c) (Pointer, Pointer) -> Void

    private let create: Create
    let append: Append
    let embed: Embed

    static let shared = HIDFunctions()

    private init?() {
        guard let ioKit = dlopen("/System/Library/Frameworks/IOKit.framework/IOKit", RTLD_LAZY),
              let skyLight = dlopen("/System/Library/PrivateFrameworks/SkyLight.framework/SkyLight", RTLD_LAZY),
              let create = dlsym(ioKit, "IOHIDEventCreateKeyboardEvent"),
              let append = dlsym(ioKit, "IOHIDEventAppendEvent"),
              let embed = dlsym(skyLight, "SLEventSetIOHIDEvent") else { return nil }
        self.create = unsafeBitCast(create, to: Create.self)
        self.append = unsafeBitCast(append, to: Append.self)
        self.embed = unsafeBitCast(embed, to: Embed.self)
    }

    /// The caller releases it.
    func keyboardEvent(_ usage: HardwareKeyEvent.Usage, down: Bool, isRepeat: Bool) -> Pointer? {
        create(nil, mach_absolute_time(), usage.page, usage.usage, down ? 1 : 0, isRepeat ? 0x10000 : 0) // kIOHIDEventOptionIsRepeat
    }

    func release(_ event: Pointer) { Unmanaged<AnyObject>.fromOpaque(event).release() }
}
