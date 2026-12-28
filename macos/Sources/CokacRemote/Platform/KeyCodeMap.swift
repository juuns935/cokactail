import AppKit
import Carbon

extension PlatformInputSession {
    struct SideModifier {
        let generic: CGEventFlags
        let device: CGEventFlags
    }

    private static let layoutCacheLock = NSLock()
    private static var layoutObserverInstalled = false
    private static var cachedLayoutSourceKey: String?
    private static var cachedLayoutASCIIMap: [UInt16: TextKeyStroke] = [:]
    private static var cachedLatinASCIIMap: [UInt16: TextKeyStroke] = [:]
    private static var sourceTypesASCII = true

    static func currentTextKeys() -> TextKeys {
        let current = currentKeyboardLayoutASCIIMap()
        return layoutCacheLock.withLock {
            TextKeys(typesASCII: sourceTypesASCII, current: current, latin: cachedLatinASCIIMap)
        }
    }

    static func primeKeyboardLayoutSnapshot() {
        if Thread.isMainThread {
            _ = refreshKeyboardLayoutASCIIMapOnMain()
        } else {
            DispatchQueue.main.async {
                _ = refreshKeyboardLayoutASCIIMapOnMain()
            }
        }
    }

    private static func inputSourceID(_ source: TISInputSource) -> String {
        guard let raw = TISGetInputSourceProperty(source, kTISPropertyInputSourceID) else { return "" }
        return Unmanaged<CFString>.fromOpaque(raw).takeUnretainedValue() as String
    }

    private static func mergeLayoutASCIIMap(from source: TISInputSource, into map: inout [UInt16: TextKeyStroke]) {
        guard let raw = TISGetInputSourceProperty(source, kTISPropertyUnicodeKeyLayoutData) else { return }
        let data = Unmanaged<CFData>.fromOpaque(raw).takeUnretainedValue()
        guard let bytes = CFDataGetBytePtr(data) else { return }
        let layoutPtr = bytes.withMemoryRebound(to: UCKeyboardLayout.self, capacity: 1) { $0 }
        let kbdType = UInt32(LMGetKbdType())
        let modifierLevels: [(UInt32, CGEventFlags)] = [
            (0, []),
            (UInt32(shiftKey >> 8) & 0xFF, .maskShift),
            (UInt32(optionKey >> 8) & 0xFF, .maskAlternate),
            (UInt32((shiftKey | optionKey) >> 8) & 0xFF, [.maskShift, .maskAlternate]),
        ]
        for (modState, flags) in modifierLevels {
            for keyCode in textLookupKeyCodes {
                var deadKeyState: UInt32 = 0
                var chars = [UniChar](repeating: 0, count: 4)
                var actualLen = 0
                let status = UCKeyTranslate(
                    layoutPtr,
                    keyCode,
                    UInt16(kUCKeyActionDown),
                    modState,
                    kbdType,
                    OptionBits(kUCKeyTranslateNoDeadKeysBit),
                    &deadKeyState,
                    chars.count,
                    &actualLen,
                    &chars
                )
                if status == noErr, deadKeyState == 0, actualLen == 1,
                   chars[0] >= 0x20, chars[0] <= 0x7E, map[chars[0]] == nil {
                    map[chars[0]] = TextKeyStroke(keyCode: keyCode, flags: flags)
                }
            }
        }
    }

    /// The first source that types a character decides its keys.
    static func layoutASCIIMap(_ sources: [TISInputSource?]) -> [UInt16: TextKeyStroke] {
        var map: [UInt16: TextKeyStroke] = [:]
        map.reserveCapacity(95)
        for case let source? in sources where map.count < 95 {
            mergeLayoutASCIIMap(from: source, into: &map)
        }
        return map
    }

    static func currentKeyboardLayoutASCIIMap() -> [UInt16: TextKeyStroke] {
        if Thread.isMainThread {
            return refreshKeyboardLayoutASCIIMapOnMain()
        }
        let cached: [UInt16: TextKeyStroke]? = layoutCacheLock.withLock {
            cachedLayoutSourceKey != nil ? cachedLayoutASCIIMap : nil
        }
        if let cached {
            return cached
        }
        DispatchQueue.main.async {
            _ = refreshKeyboardLayoutASCIIMapOnMain()
        }
        return usANSIKeyStrokes
    }

    private static func refreshKeyboardLayoutASCIIMapOnMain() -> [UInt16: TextKeyStroke] {
        if !layoutObserverInstalled {
            layoutObserverInstalled = true
            // AppKit holds distributed notifications back while the app is inactive, which is
            // this app's normal state, unless the observer asks for immediate delivery.
            CFNotificationCenterAddObserver(
                CFNotificationCenterGetDistributedCenter(), nil,
                { _, _, _, _, _ in _ = PlatformInputSession.refreshKeyboardLayoutASCIIMapOnMain() },
                kTISNotifySelectedKeyboardInputSourceChanged, nil, .deliverImmediately
            )
        }
        let typesASCII = TISCopyCurrentKeyboardInputSource().map {
            InputSourceSwitcher.isASCIICapable($0.takeRetainedValue())
        } ?? true
        layoutCacheLock.withLock { sourceTypesASCII = typesASCII }
        let current = TISCopyCurrentKeyboardLayoutInputSource()?.takeRetainedValue()
        let ascii = TISCopyCurrentASCIICapableKeyboardLayoutInputSource()?.takeRetainedValue()
        let cacheKey = "\(current.map(inputSourceID) ?? "")|\(ascii.map(inputSourceID) ?? "")"
        if let existing: [UInt16: TextKeyStroke] = layoutCacheLock.withLock({
            cachedLayoutSourceKey == cacheKey ? cachedLayoutASCIIMap : nil
        }) {
            return existing
        }
        let map = layoutASCIIMap([current, ascii]), latin = layoutASCIIMap([ascii])
        layoutCacheLock.withLock {
            cachedLayoutSourceKey = cacheKey
            cachedLayoutASCIIMap = map
            cachedLatinASCIIMap = latin
        }
        return map
    }

    private static let textLookupKeyCodes: [CGKeyCode] = [
        0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0A, 0x0B,
        0x0C, 0x0D, 0x0E, 0x0F, 0x10, 0x11, 0x12, 0x13, 0x14, 0x15, 0x16, 0x17,
        0x18, 0x19, 0x1A, 0x1B, 0x1C, 0x1D, 0x1E, 0x1F, 0x20, 0x21, 0x22, 0x23,
        0x25, 0x26, 0x27, 0x28, 0x29, 0x2A, 0x2B, 0x2C, 0x2D, 0x2E, 0x2F, 0x31,
        0x32, 0x5D, 0x5E,
    ]

    static let usANSIKeyStrokes: [UInt16: TextKeyStroke] = {
        let pairs: [(String, CGKeyCode, Bool)] = [
            ("a", 0x00, false), ("A", 0x00, true), ("s", 0x01, false), ("S", 0x01, true),
            ("d", 0x02, false), ("D", 0x02, true), ("f", 0x03, false), ("F", 0x03, true),
            ("h", 0x04, false), ("H", 0x04, true), ("g", 0x05, false), ("G", 0x05, true),
            ("z", 0x06, false), ("Z", 0x06, true), ("x", 0x07, false), ("X", 0x07, true),
            ("c", 0x08, false), ("C", 0x08, true), ("v", 0x09, false), ("V", 0x09, true),
            ("b", 0x0B, false), ("B", 0x0B, true), ("q", 0x0C, false), ("Q", 0x0C, true),
            ("w", 0x0D, false), ("W", 0x0D, true), ("e", 0x0E, false), ("E", 0x0E, true),
            ("r", 0x0F, false), ("R", 0x0F, true), ("y", 0x10, false), ("Y", 0x10, true),
            ("t", 0x11, false), ("T", 0x11, true), ("1", 0x12, false), ("!", 0x12, true),
            ("2", 0x13, false), ("@", 0x13, true), ("3", 0x14, false), ("#", 0x14, true),
            ("4", 0x15, false), ("$", 0x15, true), ("6", 0x16, false), ("^", 0x16, true),
            ("5", 0x17, false), ("%", 0x17, true), ("=", 0x18, false), ("+", 0x18, true),
            ("9", 0x19, false), ("(", 0x19, true), ("7", 0x1A, false), ("&", 0x1A, true),
            ("-", 0x1B, false), ("_", 0x1B, true), ("8", 0x1C, false), ("*", 0x1C, true),
            ("0", 0x1D, false), (")", 0x1D, true), ("]", 0x1E, false), ("}", 0x1E, true),
            ("o", 0x1F, false), ("O", 0x1F, true), ("u", 0x20, false), ("U", 0x20, true),
            ("[", 0x21, false), ("{", 0x21, true), ("i", 0x22, false), ("I", 0x22, true),
            ("p", 0x23, false), ("P", 0x23, true), ("l", 0x25, false), ("L", 0x25, true),
            ("j", 0x26, false), ("J", 0x26, true), ("'", 0x27, false), ("\"", 0x27, true),
            ("k", 0x28, false), ("K", 0x28, true), (";", 0x29, false), (":", 0x29, true),
            ("\\", 0x2A, false), ("|", 0x2A, true), (",", 0x2B, false), ("<", 0x2B, true),
            ("/", 0x2C, false), ("?", 0x2C, true), ("n", 0x2D, false), ("N", 0x2D, true),
            ("m", 0x2E, false), ("M", 0x2E, true), (".", 0x2F, false), (">", 0x2F, true),
            (" ", 0x31, false), ("`", 0x32, false), ("~", 0x32, true),
        ]
        var map: [UInt16: TextKeyStroke] = [:]
        map.reserveCapacity(pairs.count)
        for (str, code, shifted) in pairs {
            map[str.utf16.first!] = TextKeyStroke(keyCode: code, flags: shifted ? .maskShift : [])
        }
        return map
    }()

    static let sideModifiers: [CGKeyCode: SideModifier] = [
        0x3B: SideModifier(generic: .maskControl, device: CGEventFlags(rawValue: 0x00000001)),
        0x3E: SideModifier(generic: .maskControl, device: CGEventFlags(rawValue: 0x00002000)),
        0x38: SideModifier(generic: .maskShift, device: CGEventFlags(rawValue: 0x00000002)),
        0x3C: SideModifier(generic: .maskShift, device: CGEventFlags(rawValue: 0x00000004)),
        0x3A: SideModifier(generic: .maskAlternate, device: CGEventFlags(rawValue: 0x00000020)),
        0x3D: SideModifier(generic: .maskAlternate, device: CGEventFlags(rawValue: 0x00000040)),
        0x37: SideModifier(generic: .maskCommand, device: CGEventFlags(rawValue: 0x00000008)),
        0x36: SideModifier(generic: .maskCommand, device: CGEventFlags(rawValue: 0x00000010)),
    ]

    static let fnKeyCode: CGKeyCode = 0x3F
    /// Keys that can switch the input source, see `InputSourceSwitcher`.
    static let switchingKeys: Set = ["CapsLock", "Lang1"]
    static let escapeKeyCode: CGKeyCode = 0x35
    static let modifierKeys: ClosedRange<CGKeyCode> = 0x36...0x3F
    private static let nativeKeyClassificationFlags: CGEventFlags = [
        .maskNumericPad,
        .maskHelp,
        .maskSecondaryFn,
    ]
    static let keyClassificationFlags: [CGKeyCode: CGEventFlags] = {
        let source = CGEventSource(stateID: .privateState)
        var map: [CGKeyCode: CGEventFlags] = [:]
        for key in keyCodes.values where !modifierKeys.contains(key) && map[key] == nil {
            if let flags = CGEvent(keyboardEventSource: source, virtualKey: key, keyDown: true)?
                .flags.intersection(nativeKeyClassificationFlags),
               !flags.isEmpty {
                map[key] = flags
            }
        }
        return map
    }()

    static let keyCodes: [String: CGKeyCode] = {
        let table = """
        KeyA,KeyS,KeyD,KeyF,KeyH,KeyG,KeyZ,KeyX,KeyC,KeyV,IntlBackslash,KeyB,KeyQ,KeyW,KeyE,KeyR,KeyY,KeyT,\
        Digit1,Digit2,Digit3,Digit4,Digit6,Digit5,Equal,Digit9,Digit7,Minus,Digit8,Digit0,BracketRight,KeyO,\
        KeyU,BracketLeft,KeyI,KeyP,Enter,KeyL,KeyJ,Quote,KeyK,Semicolon,Backslash|IntlHash,Comma,Slash,KeyN,KeyM,Period,\
        Tab,Space,Backquote,Backspace,,Escape,MetaRight,MetaLeft,ShiftLeft,CapsLock,AltLeft,ControlLeft,\
        ShiftRight,AltRight,ControlRight,Fn,F17,NumpadDecimal,,NumpadMultiply,,NumpadAdd,,NumLock,\
        AudioVolumeUp,AudioVolumeDown,AudioVolumeMute,NumpadDivide,NumpadEnter,,NumpadSubtract,F18,F19,\
        NumpadEqual,Numpad0,Numpad1,Numpad2,Numpad3,Numpad4,Numpad5,Numpad6,Numpad7,F20,Numpad8,Numpad9,\
        IntlYen,IntlRo,NumpadComma,F5,F6,F7,F3,F8,F9,Lang2|NonConvert,F11,Lang1|KanaMode|Convert,F13,F16,F14,,F10,ContextMenu,F12,,F15,\
        Insert|Help,Home,PageUp,Delete,F4,End,F2,PageDown,F1,ArrowLeft,ArrowRight,ArrowDown,ArrowUp
        """
        var map: [String: CGKeyCode] = [:]
        map.reserveCapacity(120)
        for (i, slot) in table.split(separator: ",", omittingEmptySubsequences: false).enumerated() where !slot.isEmpty {
            let code = CGKeyCode(i)
            for name in slot.split(separator: "|") {
                map[String(name)] = code
            }
        }
        return map
    }()
}
