import AppKit
import Carbon

enum BinaryInputFrame: Equatable {
    case mouseMove(modifiers: UInt8, x: UInt16, y: UInt16, seq: UInt32)
    case mouseButton(down: Bool, modifiers: UInt8, button: UInt8, x: UInt16, y: UInt16, seq: UInt32)
    case wheel(modifiers: UInt8, isPixel: Bool, hasCoords: Bool, x: UInt16, y: UInt16, dx: Float, dy: Float)
    case key(down: Bool, modifiers: UInt8, isRepeat: Bool, code: String)
    case text(String)
    case magnify(phase: UInt8, hasPos: Bool, x: UInt16, y: UInt16, amount: Float)
    case pen(BinaryPenFrame)

    @inline(__always)
    private static func readU16(_ base: UnsafePointer<UInt8>, _ off: Int) -> UInt16 {
        UInt16(base[off]) | (UInt16(base[off + 1]) << 8)
    }

    @inline(__always)
    private static func readU32(_ base: UnsafePointer<UInt8>, _ off: Int) -> UInt32 {
        UInt32(base[off]) | (UInt32(base[off + 1]) << 8) | (UInt32(base[off + 2]) << 16) | (UInt32(base[off + 3]) << 24)
    }

    static func decode(_ data: Data) -> BinaryInputFrame? {
        data.withUnsafeBytes { decode($0) }
    }

    static func decode(_ raw: UnsafeRawBufferPointer) -> BinaryInputFrame? {
        guard !raw.isEmpty else { return nil }
        guard let base = raw.baseAddress?.assumingMemoryBound(to: UInt8.self) else { return nil }
        let count = raw.count
        let tag = base[0]
        switch tag {
        case 0x01:
            guard count == 10 else { return nil }
            return .mouseMove(modifiers: base[1], x: readU16(base, 2), y: readU16(base, 4), seq: readU32(base, 6))
        case 0x02, 0x03:
            guard count == 11 else { return nil }
            return .mouseButton(
                down: tag == 0x02, modifiers: base[1], button: base[2],
                x: readU16(base, 3), y: readU16(base, 5), seq: readU32(base, 7)
            )
        case 0x04:
            guard count == 15 else { return nil }
            let mods = base[1]
            let flags = base[2]
            let dx = Float(bitPattern: readU32(base, 7))
            let dy = Float(bitPattern: readU32(base, 11))
            guard dx.isFinite, dy.isFinite else { return nil }
            return .wheel(
                modifiers: mods, isPixel: (flags & 1) != 0, hasCoords: (flags & 2) != 0,
                x: readU16(base, 3), y: readU16(base, 5), dx: dx, dy: dy
            )
        case 0x05, 0x06:
            guard count >= 4 else { return nil }
            let codeLen = Int(base[3])
            guard codeLen > 0, count == 4 + codeLen else { return nil }
            let codeBuf = UnsafeBufferPointer(start: base.advanced(by: 4), count: codeLen)
            guard let code = String(bytes: codeBuf, encoding: .utf8) else { return nil }
            return .key(down: tag == 0x05, modifiers: base[1], isRepeat: base[2] != 0, code: code)
        case 0x07:
            guard count >= 3 else { return nil }
            let byteLen = Int(readU16(base, 1))
            guard byteLen > 0, count >= 3 + byteLen else { return nil }
            let textBuf = UnsafeBufferPointer(start: base.advanced(by: 3), count: byteLen)
            guard let text = String(bytes: textBuf, encoding: .utf8) else { return nil }
            return .text(text)
        case 0x08:
            guard count == 11 else { return nil }
            let phase = base[1]
            guard phase <= 2 else { return nil }
            let amount = Float(bitPattern: readU32(base, 7))
            guard amount.isFinite else { return nil }
            return .magnify(
                phase: phase, hasPos: (base[2] & 1) != 0,
                x: readU16(base, 3), y: readU16(base, 5), amount: amount
            )
        case 0x09:
            return BinaryPenFrame.decode(raw).map(BinaryInputFrame.pen)
        default:
            return nil
        }
    }
}

final class PlatformInputSession: NSObject, @unchecked Sendable {
    private static let queueKey = DispatchSpecificKey<Bool>()
    private static let queue: DispatchQueue = {
        let queue = DispatchQueue(label: "com.cokacdir.cokacremote.input", qos: .userInteractive)
        queue.setSpecific(key: queueKey, value: true)
        return queue
    }()
    static func perform<T>(_ body: () -> T) -> T {
        if DispatchQueue.getSpecific(key: queueKey) == true { return body() }
        return queue.sync(execute: body)
    }
    var onTextFocus: (@Sendable (Data) -> Void)?
    private let textFocus = TextFocusProbe()
    private var stopped = false
    private var display: CGDirectDisplayID
    private var bounds: CGRect
    private var keysDown: [CGKeyCode] = []
    private var mediaKeysDown: [Int] = []
    private var buttonsDown: [Int64] = []
    private var pinchLocation: CGPoint?
    private var lastPointerSeq: UInt32 = 0
    private var hasPointerSeq = false
    private var lastPointerLocation: CGPoint?
    private var lastClickButton: UInt8 = 0xFF
    private var lastClickTime: TimeInterval = 0
    private var lastClickPoint: CGPoint = .zero
    private var lastClickCount: Int64 = 1
    private var wheelAccX: Double = 0
    private var wheelAccY: Double = 0
    private var lastWheelIsPixel: Bool?
    private let stylus: PlatformStylusState
    private let postEvent: (CGEvent) -> Void
    /// `done` gets false if the key does not switch input sources here: it is then an
    /// ordinary key.
    private let switchInputSource: (_ code: String, _ done: @escaping @Sendable (_ switched: Bool) -> Void) -> Void
    /// One of `switchingKeys` was pressed and the focused app may be switching. What follows waits,
    /// so that it is typed in the new source; only the pointer keeps moving as long as nothing else waits.
    private var switchingInputSource = false
    private var switchingKey: (code: String, modifiers: Int)?
    private var waitingInput: [Data] = []
    private let postSystemKey: (_ key: CGKeyCode, _ down: Bool, _ flags: CGEventFlags) -> Bool
    private let textKeys: () -> TextKeys
    private let screenIsLocked: () -> Bool
    /// Escape is held as part of Force Quit, entered with `postSystemKey`.
    private var forceQuitDown = false
    /// The names of the keys held, and whether Fn was held when they were pressed: a key is
    /// released as what it was pressed as.
    private var pressed: [CGKeyCode: (code: String, withFn: Bool)] = [:]

    init(display: CGDirectDisplayID) {
        self.display = display
        bounds = CGDisplayBounds(display)
        stylus = PlatformStylusState(queue: Self.queue)
        postEvent = { $0.post(tap: .cghidEventTap) }
        // Input sources belong to the main thread, which this queue must never wait for.
        switchInputSource = { code, done in
            Task { @MainActor in
                if !InputSourceSwitcher.keyPressed(code, done: { done(true) }) { done(false) }
            }
        }
        postSystemKey = SystemKey.post
        textKeys = PlatformInputSession.currentTextKeys
        screenIsLocked = {
            (CGSessionCopyCurrentDictionary() as? [String: Any])?["CGSSessionScreenIsLocked"] as? Bool == true
        }
        super.init()
        stylus.modifierFlagsProvider = { [weak self] in self?.activeModifierFlags() ?? [] }
        Self.primeKeyboardLayoutSnapshot()
        NotificationCenter.default.addObserver(self, selector: #selector(updateBounds),
            name: NSApplication.didChangeScreenParametersNotification, object: nil)
    }

    init(bounds: CGRect, stylusTimeoutNs: UInt64 = 1_500_000_000,
         switchInputSource: @escaping (_ code: String, _ done: @escaping @Sendable (Bool) -> Void) -> Void = { $1(false) },
         postSystemKey: @escaping (CGKeyCode, Bool, CGEventFlags) -> Bool = { _, _, _ in false },
         textKeys: @escaping () -> TextKeys = PlatformInputSession.currentTextKeys,
         screenIsLocked: @escaping () -> Bool = { false },
         postEvent: @escaping (CGEvent) -> Void) {
        self.display = kCGNullDirectDisplay
        self.bounds = bounds
        self.stylus = PlatformStylusState(queue: Self.queue, inactivityTimeoutNs: stylusTimeoutNs)
        self.postEvent = postEvent
        self.switchInputSource = switchInputSource
        self.postSystemKey = postSystemKey
        self.textKeys = textKeys
        self.screenIsLocked = screenIsLocked
        super.init()
        stylus.modifierFlagsProvider = { [weak self] in self?.activeModifierFlags() ?? [] }
    }

    @objc private func updateBounds(_ notification: Notification) {
        Self.queue.async { [self] in
            textFocus.cancel()
            bounds = CGDisplayBounds(display)
        }
    }

    func setDisplay(_ newDisplay: CGDirectDisplayID) {
        Self.queue.async { [self] in
            guard !stopped, newDisplay != display else { return }
            textFocus.cancel()
            releaseHeldOnQueue()
            display = newDisplay
            bounds = CGDisplayBounds(newDisplay)
        }
    }

    func stop() {
        Self.queue.async { [self] in
            textFocus.cancel()
            stopped = true
            releaseHeldOnQueue()
        }
    }

    func releaseHeld() {
        Self.perform { releaseHeldOnQueue() }
    }

    private func releaseHeldOnQueue() {
        if let pinchLocation { postMagnify(at: pinchLocation, phase: 4, amount: 0) }
        pinchLocation = nil
        waitingInput.removeAll()
        switchingKey = nil
        releaseForceQuit()
        for key in mediaKeysDown {
            if let event = Self.makeMediaEvent(key, down: false, isRepeat: false, flags: []) { postEvent(event) }
        }
        mediaKeysDown.removeAll()
        for key in keysDown {
            let event = CGEvent(keyboardEventSource: nil, virtualKey: key, keyDown: false)
            if Self.modifierKeys.contains(key) { event?.type = .flagsChanged }
            event?.flags = []
            if let event, let press = pressed[key] {
                HardwareKeyEvent.embed(in: event, code: press.code, down: false, isRepeat: false, withFn: press.withFn)
            }
            if let event { postEvent(event) }
        }
        keysDown.removeAll()
        pressed.removeAll()
        if !buttonsDown.isEmpty, let point = CGEvent(source: nil)?.location ?? lastPointerLocation {
            for buttonNumber in buttonsDown {
                let up: CGEventType = buttonNumber == 0 ? .leftMouseUp : buttonNumber == 1 ? .rightMouseUp : .otherMouseUp
                if let event = Self.makeMouseEvent(type: up, point: point, cgButtonNumber: buttonNumber) {
                    event.flags = []
                    postEvent(event)
                }
            }
        }
        buttonsDown.removeAll()
        stylus.release(fallbackLocation: CGEvent(source: nil)?.location ?? lastPointerLocation, postEvent: postEvent)
        wheelAccX = 0
        wheelAccY = 0
        lastWheelIsPixel = nil
    }

    /// The session selects the display. Coordinates are normalized within its captured image.
    func handle(_ data: Data) {
        data.withUnsafeBytes { handle($0) }
    }

    func handle(_ bytes: UnsafeRawBufferPointer) {
        Self.perform {
            guard !stopped else { return }
            if switchingInputSource, bytes.first != 0x01 || !waitingInput.isEmpty {
                waitingInput.append(Data(bytes))
                return
            }
            guard let frame = BinaryInputFrame.decode(bytes) else { return }
            handleBinary(frame)
        }
    }

    private func pressSwitchingKey(code: String, modifiers: Int) {
        switchingInputSource = true
        switchingKey = (code, modifiers)
        switchInputSource(code) { [weak self] switched in
            guard let self else { return }
            Self.perform {
                guard !self.stopped else { return }
                if !switched, let key = self.switchingKey {
                    self.postNamedKey(code: key.code, down: true, modifiers: key.modifiers, isRepeat: false)
                }
                self.switchingInputSource = false
                while !self.switchingInputSource, !self.waitingInput.isEmpty {
                    guard let frame = BinaryInputFrame.decode(self.waitingInput.removeFirst()) else { continue }
                    self.handleBinary(frame)
                }
            }
        }
    }

    private func handleBinary(_ frame: BinaryInputFrame) {
        switch frame {
        case .mouseMove(let mods, let xRaw, let yRaw, let seq):
            if seq != 0 {
                if hasPointerSeq && Int32(bitPattern: seq &- lastPointerSeq) <= 0 { return }
                lastPointerSeq = seq
                hasPointerSeq = true
            }
            guard !stylus.isInContact else { return }
            let nx = Double(xRaw) / 65535.0
            let ny = Double(yRaw) / 65535.0
            guard let point = point(normalizedX: nx, normalizedY: ny) else { return }
            stylus.leaveProximity(
                fallbackLocation: point,
                modifierFlags: activeModifierFlags(),
                postEvent: postEvent
            )
            let previousLocation = lastPointerLocation
            let buttonNumber: Int64
            let type: CGEventType
            if buttonsDown.contains(0) { (buttonNumber, type) = (0, .leftMouseDragged) }
            else if buttonsDown.contains(1) { (buttonNumber, type) = (1, .rightMouseDragged) }
            else if let other = buttonsDown.first(where: { $0 >= 2 }) { (buttonNumber, type) = (other, .otherMouseDragged) }
            else { (buttonNumber, type) = (0, .mouseMoved) }
            let eventPoint: CGPoint
            let deltaX: Int64
            let deltaY: Int64
            if type == .mouseMoved {
                let resolved = Self.resolvePointerMove(
                    point: point,
                    normalizedX: nx,
                    normalizedY: ny,
                    previous: previousLocation,
                    bounds: bounds
                )
                eventPoint = resolved.point
                deltaX = resolved.deltaX
                deltaY = resolved.deltaY
            } else {
                eventPoint = point
                deltaX = 0
                deltaY = 0
            }
            lastPointerLocation = eventPoint
            guard let event = Self.makeMouseEvent(
                type: type,
                point: eventPoint,
                cgButtonNumber: buttonNumber,
                deltaX: deltaX,
                deltaY: deltaY
            ) else { return }
            event.flags = flags(fromBits: Int(mods))
            postEvent(event)

        case .mouseButton(let down, let mods, let buttonCode, let xRaw, let yRaw, let seq):
            if seq != 0 {
                if !hasPointerSeq || Int32(bitPattern: seq &- lastPointerSeq) > 0 {
                    lastPointerSeq = seq
                    hasPointerSeq = true
                }
            }
            let nx = Double(xRaw) / 65535.0
            let ny = Double(yRaw) / 65535.0
            guard let point = point(normalizedX: nx, normalizedY: ny) else { return }
            lastPointerLocation = point
            guard let buttonNumber = Self.cgButtonNumber(for: Int(buttonCode)) else { return }
            stylus.leaveProximity(
                fallbackLocation: point,
                modifierFlags: activeModifierFlags(),
                postEvent: postEvent
            )
            let type: CGEventType = buttonNumber == 0 ? (down ? .leftMouseDown : .leftMouseUp)
                                  : buttonNumber == 1 ? (down ? .rightMouseDown : .rightMouseUp)
                                  : (down ? .otherMouseDown : .otherMouseUp)
            if down {
                let now = ProcessInfo.processInfo.systemUptime
                let adjacent = hypot(point.x - lastClickPoint.x, point.y - lastClickPoint.y) < 5.0
                if buttonCode == lastClickButton && (now - lastClickTime) < 0.48 && adjacent {
                    lastClickCount = min(3, lastClickCount + 1)
                } else {
                    lastClickCount = 1
                }
                lastClickButton = buttonCode
                lastClickTime = now
                lastClickPoint = point
                if !buttonsDown.contains(buttonNumber) { buttonsDown.append(buttonNumber) }
            } else {
                buttonsDown.removeAll { $0 == buttonNumber }
            }
            guard let event = Self.makeMouseEvent(type: type, point: point, cgButtonNumber: buttonNumber) else { return }
            event.setIntegerValueField(.mouseEventClickState, value: lastClickCount)
            event.flags = flags(fromBits: Int(mods))
            postEvent(event)
            if !down, buttonNumber == 0, let completion = onTextFocus {
                textFocus.request(bounds: bounds, completion: completion)
            }

        case .wheel(let mods, let isPixel, let hasCoords, let xRaw, let yRaw, let dx, let dy):
            let location: CGPoint?
            if hasCoords {
                let nx = Double(xRaw) / 65535.0
                let ny = Double(yRaw) / 65535.0
                guard let point = point(normalizedX: nx, normalizedY: ny) else { return }
                lastPointerLocation = point
                location = point
            } else {
                location = lastPointerLocation ?? CGEvent(source: nil)?.location
            }
            if lastWheelIsPixel != isPixel {
                wheelAccX = 0
                wheelAccY = 0
                lastWheelIsPixel = isPixel
            }
            let wheel1 = Self.stepWheelAxis(&wheelAccY, delta: -Double(dy))
            let wheel2 = Self.stepWheelAxis(&wheelAccX, delta: -Double(dx))
            guard wheel1 != 0 || wheel2 != 0 else { return }
            stylus.leaveProximity(
                fallbackLocation: location,
                modifierFlags: activeModifierFlags(),
                postEvent: postEvent
            )
            let units: CGScrollEventUnit = isPixel ? .pixel : .line
            guard let event = CGEvent(scrollWheelEvent2Source: nil, units: units, wheelCount: 2,
                                      wheel1: wheel1, wheel2: wheel2, wheel3: 0) else { return }
            if let location {
                event.location = location
            }
            event.flags = flags(fromBits: Int(mods))
            postEvent(event)

        case .key(let down, let mods, let isRepeat, let code):
            postKey(code: code, down: down, modifiers: Int(mods), isRepeat: isRepeat)

        case .text(let text):
            postText(text)

        case .magnify(let phase, let hasPos, let xRaw, let yRaw, let amount):
            let location: CGPoint
            if hasPos {
                let nx = Double(xRaw) / 65535.0
                let ny = Double(yRaw) / 65535.0
                guard let pt = point(normalizedX: nx, normalizedY: ny) else { return }
                location = pt
            } else {
                guard let pt = pinchLocation ?? lastPointerLocation ?? CGEvent(source: nil)?.location else { return }
                location = pt
            }
            switch phase {
            case 0:
                stylus.leaveProximity(
                    fallbackLocation: location,
                    modifierFlags: activeModifierFlags(),
                    postEvent: postEvent
                )
                pinchLocation = location
                postMagnify(at: location, phase: 1, amount: 0)
            case 1 where pinchLocation != nil:
                stylus.leaveProximity(
                    fallbackLocation: location,
                    modifierFlags: activeModifierFlags(),
                    postEvent: postEvent
                )
                pinchLocation = location
                postMagnify(at: location, phase: 2, amount: Double(amount))
            case 2 where pinchLocation != nil:
                stylus.leaveProximity(
                    fallbackLocation: location,
                    modifierFlags: activeModifierFlags(),
                    postEvent: postEvent
                )
                postMagnify(at: location, phase: 4, amount: 0)
                pinchLocation = nil
            default:
                return
            }

        case .pen(let pen):
            let nx = Double(pen.x) / 65535.0
            let ny = Double(pen.y) / 65535.0
            guard let pt = point(normalizedX: nx, normalizedY: ny) else { return }
            lastPointerLocation = pt
            if stylus.handle(
                pen,
                point: pt,
                modifierFlags: activeModifierFlags(),
                postEvent: postEvent
            ), pen.phase == .up, let completion = onTextFocus {
                textFocus.request(bounds: bounds, completion: completion)
            }
        }
    }

    private static func cgButtonNumber(for domButton: Int) -> Int64? {
        switch domButton {
        case 0: return 0
        case 1: return 2
        case 2: return 1
        case 3: return 3
        case 4: return 4
        default: return nil
        }
    }

    static func resolvePointerMove(
        point: CGPoint,
        normalizedX: Double,
        normalizedY: Double,
        previous: CGPoint?,
        bounds: CGRect
    ) -> (point: CGPoint, deltaX: Int64, deltaY: Int64) {
        var resolved = point
        let atLeft = !bounds.isEmpty && normalizedX <= 0
        let atRight = !bounds.isEmpty && !atLeft && normalizedX >= 1
        let atBottom = !bounds.isEmpty && normalizedY >= 1
        if atLeft {
            resolved.x = bounds.minX
        } else if atRight {
            resolved.x = bounds.maxX - 1
        }
        if atBottom {
            resolved.y = bounds.maxY - 1
        }
        var dx: Int64 = previous.map { Int64((resolved.x - $0.x).rounded()) } ?? 0
        var dy: Int64 = previous.map { Int64((resolved.y - $0.y).rounded()) } ?? 0
        if atLeft {
            dx = min(dx, -4)
        } else if atRight {
            dx = max(dx, 4)
        }
        if atBottom {
            dy = max(dy, 4)
        }
        return (resolved, dx, dy)
    }

    private static func makeMouseEvent(
        type: CGEventType,
        point: CGPoint,
        cgButtonNumber: Int64,
        deltaX: Int64 = 0,
        deltaY: Int64 = 0
    ) -> CGEvent? {
        let button: CGMouseButton = cgButtonNumber == 0 ? .left : cgButtonNumber == 1 ? .right : .center
        guard let event = CGEvent(mouseEventSource: nil, mouseType: type, mouseCursorPosition: point, mouseButton: button) else { return nil }
        if cgButtonNumber >= 2 {
            event.setIntegerValueField(.mouseEventButtonNumber, value: cgButtonNumber)
        }
        if deltaX != 0 {
            event.setIntegerValueField(.mouseEventDeltaX, value: deltaX)
        }
        if deltaY != 0 {
            event.setIntegerValueField(.mouseEventDeltaY, value: deltaY)
        }
        return event
    }

    private func postKey(code: String, down: Bool, modifiers: Int, isRepeat: Bool) {
        // A Mac gets the Korean/English key as HangulMode from the web page and as Lang1 from the
        // Android viewer. It is one key, with one switch.
        let code = code == "HangulMode" ? "Lang1" : code
        if Self.switchingKeys.contains(code) {
            if down {
                if !isRepeat { pressSwitchingKey(code: code, modifiers: modifiers) }
                return
            }
            guard let key = Self.keyCode(for: code), keysDown.contains(key) else { return } // its press switched the input source
        }
        postNamedKey(code: code, down: down, modifiers: modifiers, isRepeat: isRepeat)
    }

    private func postNamedKey(code: String, down: Bool, modifiers: Int, isRepeat: Bool) {
        if let mediaKey = Self.mediaKey(for: code) {
            if !down {
                mediaKeysDown.removeAll { $0 == mediaKey }
            } else if !mediaKeysDown.contains(mediaKey) {
                mediaKeysDown.append(mediaKey)
            }
            if let event = Self.makeMediaEvent(mediaKey, down: down, isRepeat: isRepeat,
                                               flags: flags(fromBits: modifiers)) { postEvent(event) }
            return
        }
        if code == "Escape", enterForceQuit(down: down, modifiers: modifiers, isRepeat: isRepeat) { return }
        guard let key = Self.keyCode(for: code),
              let event = CGEvent(keyboardEventSource: nil, virtualKey: key, keyDown: down) else { return }
        let press = pressed[key] ?? (code: code, withFn: keysDown.contains(Self.fnKeyCode))
        pressed[key] = down ? press : nil
        if down {
            if !keysDown.contains(key) { keysDown.append(key) }
        } else {
            keysDown.removeAll { $0 == key }
        }
        if Self.modifierKeys.contains(key) { event.type = .flagsChanged }
        let extra: CGEventFlags = down ? (Self.sideModifiers[key]?.generic ?? []) : []
        var eventFlags = flags(fromBits: modifiers, extra: extra)
        if let classification = Self.keyClassificationFlags[key] {
            eventFlags.formUnion(classification)
        }
        if keysDown.contains(Self.fnKeyCode) {
            eventFlags.insert(.maskSecondaryFn)
        }
        event.flags = eventFlags
        if isRepeat { event.setIntegerValueField(.keyboardEventAutorepeat, value: 1) }
        HardwareKeyEvent.embed(in: event, code: code, down: down, isRepeat: isRepeat, withFn: press.withFn)
        postEvent(event)
    }

    /// True if Escape was entered as part of Force Quit.
    private func enterForceQuit(down: Bool, modifiers: Int, isRepeat: Bool) -> Bool {
        if forceQuitDown {
            if !down { releaseForceQuit() }
            return true
        }
        let commandOption = 4 | 8
        // Without the bits that tell a left modifier from a right one (the lower 16).
        let held = flags(fromBits: modifiers).intersection(CGEventFlags(rawValue: 0xFFFF_0000))
        guard down, !isRepeat, modifiers & commandOption == commandOption, !keysDown.contains(Self.escapeKeyCode),
              postSystemKey(Self.escapeKeyCode, true, held) else { return false }
        forceQuitDown = true
        return true
    }

    /// Lets go of the modifiers there too: their own release goes another way, and they would
    /// stay held for this Mac's keyboard.
    private func releaseForceQuit() {
        guard forceQuitDown else { return }
        forceQuitDown = false
        _ = postSystemKey(Self.escapeKeyCode, false, [])
    }

    // MARK: - Every key

    /// The viewer app sends a key that has no web name by its number: "MacKey<virtual key
    /// code>" or "MacMediaKey<NX_KEYTYPE>". No key is lost for want of a name.
    static func keyCode(for code: String) -> CGKeyCode? {
        keyCodes[code] ?? number(in: code, after: "MacKey", max: 0xFF).map { CGKeyCode($0) }
    }

    static func mediaKey(for code: String) -> Int? {
        mediaKeys[code] ?? number(in: code, after: "MacMediaKey", max: 0xFF)
    }

    private static func number(in code: String, after prefix: String, max: Int) -> Int? {
        guard code.hasPrefix(prefix), let value = Int(code.dropFirst(prefix.count)), (0...max).contains(value) else { return nil }
        return value
    }

    /// NX_KEYTYPE_* (ev_keymap.h). Keyboards report these keys as system-defined events, not
    /// as key codes.
    private static let mediaKeys: [String: Int] = [
        "AudioVolumeUp": 0, "AudioVolumeDown": 1, "AudioVolumeMute": 7,
        "MediaPlayPause": 16, "MediaTrackNext": 17, "MediaTrackPrevious": 18,
    ]

    private static func makeMediaEvent(_ key: Int, down: Bool, isRepeat: Bool, flags: CGEventFlags) -> CGEvent? {
        let state = down ? 0x0A : 0x0B
        let modifiers = NSEvent.ModifierFlags(rawValue: UInt(flags.rawValue) | UInt(state << 8))
        return NSEvent.otherEvent(with: .systemDefined, location: .zero, modifierFlags: modifiers,
                                  timestamp: ProcessInfo.processInfo.systemUptime, windowNumber: 0, context: nil,
                                  subtype: 8, // NX_SUBTYPE_AUX_CONTROL_BUTTONS
                                  data1: (key << 16) | (state << 8) | (isRepeat ? 1 : 0), data2: -1)?.cgEvent
    }

    struct TextKeyStroke: Equatable {
        let keyCode: CGKeyCode
        let flags: CGEventFlags
    }

    /// The keys that type each ASCII character.
    struct TextKeys {
        /// False for an input source such as Korean, which turns keys into its own letters.
        var typesASCII: Bool
        var current: [UInt16: TextKeyStroke]
        /// In the Latin layout, whatever the input source is.
        var latin: [UInt16: TextKeyStroke]
    }

    private func postText(_ text: String) {
        // The lock screen takes nothing but keys, and reads them in the Latin layout.
        let keys = textKeys(), locked = screenIsLocked()
        let layoutMap = locked ? keys.latin : keys.current
        let asKeys = locked || keys.typesASCII
        for character in text {
            if asKeys || character.isNewline || character == "\t",
               let stroke = Self.resolveASCIITextKeyStroke(for: character, layoutMap: layoutMap) {
                for down in [true, false] {
                    guard let event = CGEvent(keyboardEventSource: nil, virtualKey: stroke.keyCode, keyDown: down) else { return }
                    event.flags = stroke.flags
                    postEvent(event)
                }
            } else {
                let units = Array(String(character).utf16)
                for down in [true, false] {
                    guard let event = CGEvent(keyboardEventSource: nil, virtualKey: 0, keyDown: down) else { return }
                    event.flags = []
                    event.keyboardSetUnicodeString(stringLength: units.count, unicodeString: units)
                    postEvent(event)
                }
            }
        }
    }

    static func resolveASCIITextKeyStroke(
        for character: Character,
        layoutMap: [UInt16: TextKeyStroke]? = nil
    ) -> TextKeyStroke? {
        if character == "\n" || character == "\r" || character == "\r\n" {
            return TextKeyStroke(keyCode: 0x24, flags: [])
        }
        if character == "\t" {
            return TextKeyStroke(keyCode: 0x30, flags: [])
        }
        let scalars = character.unicodeScalars
        guard scalars.count == 1, let scalar = scalars.first,
              scalar.value >= 0x20, scalar.value <= 0x7E else {
            return nil
        }
        let utf16 = UInt16(scalar.value)
        if let layoutMap, let mapped = layoutMap[utf16] {
            return mapped
        }
        return usANSIKeyStrokes[utf16]
    }

    private func postMagnify(at point: CGPoint, phase: Int64, amount: Double) {
        guard let event = CGEvent(source: nil) else { return }
        event.type = CGEventType(rawValue: 29)!
        event.location = point
        event.setIntegerValueField(CGEventField(rawValue: 110)!, value: 8)
        event.setIntegerValueField(CGEventField(rawValue: 132)!, value: phase)
        event.setDoubleValueField(CGEventField(rawValue: 113)!, value: amount)
        postEvent(event)
    }

    private func point(normalizedX x: Double, normalizedY y: Double) -> CGPoint? {
        guard !bounds.isEmpty else { return nil }
        return CGPoint(x: bounds.minX + min(max(x, 0), 1) * (bounds.width - 1),
                       y: bounds.minY + min(max(y, 0), 1) * (bounds.height - 1))
    }

    private static func stepWheelAxis(_ acc: inout Double, delta: Double) -> Int32 {
        guard delta.isFinite, delta != 0 else { return 0 }
        let eps = 1e-5
        if (acc > 0 && delta < 0) || (acc < 0 && delta > 0) {
            acc = 0
        }
        let minVal = Double(Int32.min)
        let maxVal = Double(Int32.max)
        acc = min(max(acc + delta, minVal), maxVal)
        let whole = trunc(acc + (acc >= 0 ? eps : -eps))
        let step = Int32(min(max(whole, minVal), maxVal))
        if step != 0 {
            acc -= Double(step)
            if abs(acc) < eps { acc = 0 }
        }
        return step
    }

    private func flags(fromBits bits: Int, extra: CGEventFlags = []) -> CGEventFlags {
        var flags = extra
        if bits & 1 != 0 { flags.insert(.maskShift) }
        if bits & 2 != 0 { flags.insert(.maskControl) }
        if bits & 4 != 0 { flags.insert(.maskAlternate) }
        if bits & 8 != 0 { flags.insert(.maskCommand) }
        if bits & 16 != 0 { flags.insert(.maskAlphaShift) }
        for key in keysDown {
            if let side = Self.sideModifiers[key], flags.contains(side.generic) {
                flags.insert(side.device)
            }
        }
        return flags
    }

    private func activeModifierFlags() -> CGEventFlags {
        var flags: CGEventFlags = []
        for key in keysDown {
            if let side = Self.sideModifiers[key] {
                flags.insert(side.generic)
                flags.insert(side.device)
            } else if key == Self.fnKeyCode {
                flags.insert(.maskSecondaryFn)
            } else if key == 0x39 {
                flags.insert(.maskAlphaShift)
            }
        }
        return flags
    }
}
