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
        // Selecting a Korean, Chinese or Japanese source through the TIS calls from a
        // background app can change the menu bar only, so macOS's own shortcut comes first.
        if let shortcut = previousSourceShortcut() { return .press(shortcut) }
        return selectOtherSource() ? .done : .none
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

    // MARK: - TIS fallback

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

    private static func selectOtherSource() -> Bool {
        guard let current = TISCopyCurrentKeyboardInputSource()?.takeRetainedValue() else { return false }
        let target = isASCIICapable(current)
            ? enabledSources().first { !isASCIICapable($0) }
            : TISCopyCurrentASCIICapableKeyboardInputSource()?.takeRetainedValue()
        guard let target else { return false }
        return TISSelectInputSource(target) == noErr
    }
}
