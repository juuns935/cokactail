import AppKit
import Carbon
import Foundation
import XCTest
@testable import CokacRemote

final class BinaryInputTests: XCTestCase {
    func testDecodeMouseMove() {
        // type=0x01, mods=0x05 (Shift|Alt), x=0x8000 (32768), y=0xFFFF (65535), seq=0x01020304
        let bytes: [UInt8] = [
            0x01,
            0x05,
            0x00, 0x80,
            0xFF, 0xFF,
            0x04, 0x03, 0x02, 0x01,
        ]
        let frame = BinaryInputFrame.decode(Data(bytes))
        XCTAssertEqual(frame, .mouseMove(modifiers: 0x05, x: 32768, y: 65535, seq: 0x01020304))
    }

    func testDecodeMouseDownAndUp() {
        // mousedown: type=0x02, mods=0x08 (Meta), button=2 (right), x=0x0000, y=0x4000, seq=42
        let downBytes: [UInt8] = [
            0x02,
            0x08,
            0x02,
            0x00, 0x00,
            0x00, 0x40,
            0x2A, 0x00, 0x00, 0x00,
        ]
        XCTAssertEqual(
            BinaryInputFrame.decode(Data(downBytes)),
            .mouseButton(down: true, modifiers: 0x08, button: 2, x: 0, y: 16384, seq: 42)
        )

        // mouseup: type=0x03, mods=0x00, button=0 (left), x=0x1234, y=0x5678, seq=43
        let upBytes: [UInt8] = [
            0x03,
            0x00,
            0x00,
            0x34, 0x12,
            0x78, 0x56,
            0x2B, 0x00, 0x00, 0x00,
        ]
        XCTAssertEqual(
            BinaryInputFrame.decode(Data(upBytes)),
            .mouseButton(down: false, modifiers: 0x00, button: 0, x: 0x1234, y: 0x5678, seq: 43)
        )
    }

    private static func makeMoveFrame(mods: UInt8 = 0, x: UInt16, y: UInt16, seq: UInt32) -> Data {
        var data = Data([0x01, mods])
        var xLE = x.littleEndian
        var yLE = y.littleEndian
        var seqLE = seq.littleEndian
        withUnsafeBytes(of: &xLE) { data.append(contentsOf: $0) }
        withUnsafeBytes(of: &yLE) { data.append(contentsOf: $0) }
        withUnsafeBytes(of: &seqLE) { data.append(contentsOf: $0) }
        return data
    }

    private static func makeButtonFrame(down: Bool, mods: UInt8 = 0, button: UInt8 = 0, x: UInt16, y: UInt16, seq: UInt32) -> Data {
        var data = Data([down ? 0x02 : 0x03, mods, button])
        var xLE = x.littleEndian
        var yLE = y.littleEndian
        var seqLE = seq.littleEndian
        withUnsafeBytes(of: &xLE) { data.append(contentsOf: $0) }
        withUnsafeBytes(of: &yLE) { data.append(contentsOf: $0) }
        withUnsafeBytes(of: &seqLE) { data.append(contentsOf: $0) }
        return data
    }

    private static func makeWheelFrame(mods: UInt8 = 0, isPixel: Bool = true, hasCoords: Bool = true, x: UInt16 = 0, y: UInt16 = 0, dx: Float, dy: Float) -> Data {
        let flags: UInt8 = (isPixel ? 1 : 0) | (hasCoords ? 2 : 0)
        var data = Data([0x04, mods, flags])
        var xLE = x.littleEndian
        var yLE = y.littleEndian
        var dxLE = dx.bitPattern.littleEndian
        var dyLE = dy.bitPattern.littleEndian
        withUnsafeBytes(of: &xLE) { data.append(contentsOf: $0) }
        withUnsafeBytes(of: &yLE) { data.append(contentsOf: $0) }
        withUnsafeBytes(of: &dxLE) { data.append(contentsOf: $0) }
        withUnsafeBytes(of: &dyLE) { data.append(contentsOf: $0) }
        return data
    }

    func testDecodeWheelFractionalAndFlags() {
        let pixelFrame = Self.makeWheelFrame(
            mods: 0x02,
            isPixel: true,
            hasCoords: true,
            x: 0x8000,
            y: 0x4000,
            dx: -12.5,
            dy: 3.25
        )

        XCTAssertEqual(pixelFrame.count, 15)
        XCTAssertEqual(
            BinaryInputFrame.decode(pixelFrame),
            .wheel(modifiers: 0x02, isPixel: true, hasCoords: true, x: 0x8000, y: 0x4000, dx: -12.5, dy: 3.25)
        )

        // flags=0 -> line units, no coords
        var lineFrame = pixelFrame
        lineFrame[2] = 0x00
        XCTAssertEqual(
            BinaryInputFrame.decode(lineFrame),
            .wheel(modifiers: 0x02, isPixel: false, hasCoords: false, x: 0x8000, y: 0x4000, dx: -12.5, dy: 3.25)
        )
    }

    func testDecodeWheelRejectsNonFiniteFloats() {
        let nanFrame = Self.makeWheelFrame(dx: .nan, dy: 0)
        XCTAssertNil(BinaryInputFrame.decode(nanFrame))

        let infFrame = Self.makeWheelFrame(dx: 0, dy: .infinity)
        XCTAssertNil(BinaryInputFrame.decode(infFrame))
    }

    func testDecodeKeyDownAndUp() {
        let downCode = Array("KeyA".utf8)
        let downBytes: [UInt8] = [0x05, 0x09, 0x01, UInt8(downCode.count)] + downCode
        XCTAssertEqual(
            BinaryInputFrame.decode(Data(downBytes)),
            .key(down: true, modifiers: 0x09, isRepeat: true, code: "KeyA")
        )

        let upCode = Array("ShiftLeft".utf8)
        let upBytes: [UInt8] = [0x06, 0x00, 0x00, UInt8(upCode.count)] + upCode
        XCTAssertEqual(
            BinaryInputFrame.decode(Data(upBytes)),
            .key(down: false, modifiers: 0x00, isRepeat: false, code: "ShiftLeft")
        )
    }

    func testDecodeRejectsInvalidAndJSONPayloads() {
        // Empty
        XCTAssertNil(BinaryInputFrame.decode(Data()))
        // JSON payload starts with '{' (0x7B)
        XCTAssertNil(BinaryInputFrame.decode(Data("{\"type\":\"pointer\"}".utf8)))
        // Plain control strings
        XCTAssertNil(BinaryInputFrame.decode(Data("request-keyframe".utf8)))
        XCTAssertNil(BinaryInputFrame.decode(Data("video-ready".utf8)))
        // Unknown tags
        XCTAssertNil(BinaryInputFrame.decode(Data([0x00, 0, 0, 0, 0, 0, 0, 0, 0, 0])))
        XCTAssertNil(BinaryInputFrame.decode(Data([0x09, 0, 0, 0, 0, 0, 0, 0, 0, 0])))
        // Truncated / oversized fixed frames
        XCTAssertNil(BinaryInputFrame.decode(Data([0x01, 0, 0, 0, 0, 0, 0, 0, 0])))
        XCTAssertNil(BinaryInputFrame.decode(Data([0x01, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0])))
        XCTAssertNil(BinaryInputFrame.decode(Data([0x02, 0, 0, 0, 0, 0, 0, 0, 0, 0])))
        XCTAssertNil(BinaryInputFrame.decode(Data([0x04, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0])))
        XCTAssertNil(BinaryInputFrame.decode(Data([0x04, 0, 3, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0])))
        XCTAssertNil(BinaryInputFrame.decode(Data([0x04, 0, 3, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0])))
        // Invalid key codeLen (0, truncated, trailing garbage, invalid UTF-8)
        XCTAssertNil(BinaryInputFrame.decode(Data([0x05, 0, 0, 0])))
        XCTAssertNil(BinaryInputFrame.decode(Data([0x05, 0, 0, 4, 0x4B, 0x65])))
        XCTAssertNil(BinaryInputFrame.decode(Data([0x05, 0, 0, 2, 0x4B, 0x65, 0x79])))
        XCTAssertNil(BinaryInputFrame.decode(Data([0x05, 0, 0, 2, 0xFF, 0xFE])))
        // Invalid BIN_TEXT (0x07): truncated header, zero length, truncated body, invalid UTF-8
        XCTAssertNil(BinaryInputFrame.decode(Data([0x07])))
        XCTAssertNil(BinaryInputFrame.decode(Data([0x07, 0x01])))
        XCTAssertNil(BinaryInputFrame.decode(Data([0x07, 0x00, 0x00])))
        XCTAssertNil(BinaryInputFrame.decode(Data([0x07, 0x04, 0x00, 0x61, 0x62])))
        XCTAssertNil(BinaryInputFrame.decode(Data([0x07, 0x02, 0x00, 0xFF, 0xFE])))
        // Invalid BIN_MAGNIFY (0x08): wrong length, invalid phase, non-finite amount
        XCTAssertNil(BinaryInputFrame.decode(Data([0x08, 0, 1, 0, 0, 0, 0, 0, 0, 0])))
        XCTAssertNil(BinaryInputFrame.decode(Data([0x08, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0])))
        XCTAssertNil(BinaryInputFrame.decode(Self.makeMagnifyFrame(phase: 3, hasPos: true, x: 0, y: 0, amount: 0.1)))
        XCTAssertNil(BinaryInputFrame.decode(Self.makeMagnifyFrame(phase: 1, hasPos: true, x: 0, y: 0, amount: .nan)))
        XCTAssertNil(BinaryInputFrame.decode(Self.makeMagnifyFrame(phase: 1, hasPos: true, x: 0, y: 0, amount: .infinity)))
    }

    private static func makeTextFrame(_ text: String) -> Data {
        let utf8 = Array(text.utf8)
        var data = Data([0x07])
        var lenLE = UInt16(utf8.count).littleEndian
        withUnsafeBytes(of: &lenLE) { data.append(contentsOf: $0) }
        data.append(contentsOf: utf8)
        return data
    }

    private static func makeMagnifyFrame(phase: UInt8, hasPos: Bool, x: UInt16, y: UInt16, amount: Float) -> Data {
        var data = Data([0x08, phase, hasPos ? 1 : 0])
        var xLE = x.littleEndian
        var yLE = y.littleEndian
        var amountLE = amount.bitPattern.littleEndian
        withUnsafeBytes(of: &xLE) { data.append(contentsOf: $0) }
        withUnsafeBytes(of: &yLE) { data.append(contentsOf: $0) }
        withUnsafeBytes(of: &amountLE) { data.append(contentsOf: $0) }
        return data
    }

    func testDecodeTextAndMagnifyFrames() {
        let textFrame = Self.makeTextFrame("Hi 世界 😀")
        XCTAssertEqual(BinaryInputFrame.decode(textFrame), .text("Hi 世界 😀"))

        let padded = textFrame + Data([0x00, 0x00])
        XCTAssertEqual(BinaryInputFrame.decode(padded), .text("Hi 世界 😀"))

        let magBegin = Self.makeMagnifyFrame(phase: 0, hasPos: true, x: 0x8000, y: 0x4000, amount: 0.0)
        XCTAssertEqual(magBegin.count, 11)
        XCTAssertEqual(
            BinaryInputFrame.decode(magBegin),
            .magnify(phase: 0, hasPos: true, x: 0x8000, y: 0x4000, amount: 0.0)
        )

        let magChange = Self.makeMagnifyFrame(phase: 1, hasPos: false, x: 0, y: 0, amount: -0.25)
        XCTAssertEqual(
            BinaryInputFrame.decode(magChange),
            .magnify(phase: 1, hasPos: false, x: 0, y: 0, amount: -0.25)
        )

        XCTAssertNil(BinaryInputFrame.decode(Data(#"{"type":"pointer","action":"move","x":0.5,"y":0.5}"#.utf8)))
        XCTAssertNil(BinaryInputFrame.decode(Data(#"{"type":"text","text":"abc"}"#.utf8)))
    }

    @MainActor
    func testStaleMoveRejectedWhileButtonHeld() {
        var posted: [CGEvent] = []
        let session = PlatformInputSession(bounds: CGRect(x: 0, y: 0, width: 1001, height: 1001)) {
            posted.append($0)
        }

        // mousedown seq=11 arrives on ordered channel
        session.handle(Self.makeButtonFrame(down: true, button: 0, x: 0x8000, y: 0x8000, seq: 11))
        XCTAssertEqual(posted.count, 1)
        XCTAssertEqual(posted[0].type, .leftMouseDown)

        // Stale unordered hover mousemove seq=10 arrives while left button is held: must be rejected!
        session.handle(Self.makeMoveFrame(x: 0x1000, y: 0x1000, seq: 10))
        XCTAssertEqual(posted.count, 1)

        // Duplicate seq=11 while button held: also rejected
        session.handle(Self.makeMoveFrame(x: 0x2000, y: 0x2000, seq: 11))
        XCTAssertEqual(posted.count, 1)

        // Fresh drag mousemove seq=12 arrives: accepted as leftMouseDragged
        session.handle(Self.makeMoveFrame(x: 0xC000, y: 0xC000, seq: 12))
        XCTAssertEqual(posted.count, 2)
        XCTAssertEqual(posted[1].type, .leftMouseDragged)
        XCTAssertEqual(posted[1].location.x, Double(0xC000) / 65535.0 * 1000.0, accuracy: 0.5)
        XCTAssertEqual(posted[1].location.y, Double(0xC000) / 65535.0 * 1000.0, accuracy: 0.5)
    }

    @MainActor
    func testPointerSeqWraparound() {
        var posted: [CGEvent] = []
        let session = PlatformInputSession(bounds: CGRect(x: 0, y: 0, width: 1001, height: 1001)) {
            posted.append($0)
        }

        // First seq at 0xFFFF_FFFF is always accepted
        session.handle(Self.makeMoveFrame(x: 0x1000, y: 0x1000, seq: 0xFFFF_FFFF))
        XCTAssertEqual(posted.count, 1)

        // Wraparound 0xFFFF_FFFF -> 1 must be accepted
        session.handle(Self.makeMoveFrame(x: 0x2000, y: 0x2000, seq: 1))
        XCTAssertEqual(posted.count, 2)

        // Delayed pre-wraparound frame 0xFFFF_FFFF must be rejected
        session.handle(Self.makeMoveFrame(x: 0x3000, y: 0x3000, seq: 0xFFFF_FFFF))
        XCTAssertEqual(posted.count, 2)

        // Older button seq=0xFFFF_FFFE executes but must NOT regress lastPointerSeq below 1
        session.handle(Self.makeButtonFrame(down: true, button: 0, x: 0x2000, y: 0x2000, seq: 0xFFFF_FFFE))
        XCTAssertEqual(posted.count, 3)
        XCTAssertEqual(posted[2].type, .leftMouseDown)

        // Reject repeated seq=1 at lastPointerSeq=1
        session.handle(Self.makeMoveFrame(x: 0x4000, y: 0x4000, seq: 1))
        XCTAssertEqual(posted.count, 3)

        // seq=2 is newer, accepted as drag
        session.handle(Self.makeMoveFrame(x: 0x5000, y: 0x5000, seq: 2))
        XCTAssertEqual(posted.count, 4)
        XCTAssertEqual(posted[3].type, .leftMouseDragged)

        // Also verify button-initiated wraparound (button seq=0xFFFF_FFFF -> move seq=1)
        var posted2: [CGEvent] = []
        let session2 = PlatformInputSession(bounds: CGRect(x: 0, y: 0, width: 1001, height: 1001)) {
            posted2.append($0)
        }
        session2.handle(Self.makeButtonFrame(down: true, button: 0, x: 0x1000, y: 0x1000, seq: 0xFFFF_FFFF))
        session2.handle(Self.makeMoveFrame(x: 0x2000, y: 0x2000, seq: 1))
        XCTAssertEqual(posted2.count, 2)
        XCTAssertEqual(posted2[1].type, .leftMouseDragged)
    }

    @MainActor
    func testBinaryWheelAppliesCoordinates() {
        var posted: [CGEvent] = []
        let session = PlatformInputSession(bounds: CGRect(x: 100, y: 200, width: 1001, height: 501)) {
            posted.append($0)
        }

        // Wheel with hasCoords=true must apply (x, y) to scroll event location
        session.handle(Self.makeWheelFrame(
            mods: 0x01,
            isPixel: true,
            hasCoords: true,
            x: 0x8000,
            y: 0x4000,
            dx: -12.5,
            dy: 3.25
        ))
        XCTAssertEqual(posted.count, 1)
        XCTAssertEqual(posted[0].type, .scrollWheel)
        let expectedX = 100.0 + Double(0x8000) / 65535.0 * 1000.0
        let expectedY = 200.0 + Double(0x4000) / 65535.0 * 500.0
        XCTAssertEqual(posted[0].location.x, expectedX, accuracy: 0.5)
        XCTAssertEqual(posted[0].location.y, expectedY, accuracy: 0.5)

        // Wheel with hasCoords=false falls back to lastPointerLocation
        session.handle(Self.makeWheelFrame(
            mods: 0x00,
            isPixel: false,
            hasCoords: false,
            x: 0,
            y: 0,
            dx: 0,
            dy: 5
        ))
        XCTAssertEqual(posted.count, 2)
        XCTAssertEqual(posted[1].type, .scrollWheel)
        XCTAssertEqual(posted[1].location.x, expectedX, accuracy: 0.5)
        XCTAssertEqual(posted[1].location.y, expectedY, accuracy: 0.5)
    }

    private static func makeKeyFrame(down: Bool, mods: UInt8 = 0, isRepeat: Bool = false, code: String) -> Data {
        let codeBytes = Array(code.utf8)
        return Data([down ? 0x05 : 0x06, mods, isRepeat ? 0x01 : 0x00, UInt8(codeBytes.count)] + codeBytes)
    }

    @MainActor
    func testArrowKeyPreservesNativeClassificationFlags() {
        var posted: [CGEvent] = []
        let session = PlatformInputSession(bounds: CGRect(x: 0, y: 0, width: 1001, height: 1001)) {
            posted.append($0)
        }

        let arrows: [(code: String, keyCode: Int64)] = [
            ("ArrowLeft", 0x7B),
            ("ArrowRight", 0x7C),
            ("ArrowDown", 0x7D),
            ("ArrowUp", 0x7E),
        ]
        let ctrlArrowFlags: CGEventFlags = [.maskControl, .maskNumericPad, .maskSecondaryFn]

        for arrow in arrows {
            posted.removeAll()
            session.handle(Self.makeKeyFrame(down: true, mods: 0x02, code: arrow.code))
            session.handle(Self.makeKeyFrame(down: false, mods: 0x02, code: arrow.code))
            XCTAssertEqual(posted.count, 2)
            XCTAssertEqual(posted[0].type, .keyDown)
            XCTAssertEqual(posted[1].type, .keyUp)
            XCTAssertEqual(posted[0].getIntegerValueField(.keyboardEventKeycode), arrow.keyCode)
            XCTAssertEqual(posted[1].getIntegerValueField(.keyboardEventKeycode), arrow.keyCode)
            XCTAssertEqual(posted[0].flags, ctrlArrowFlags)
            XCTAssertEqual(posted[1].flags, ctrlArrowFlags)
        }

        posted.removeAll()
        session.handle(Self.makeKeyFrame(down: true, mods: 0x00, code: "ArrowLeft"))
        session.handle(Self.makeKeyFrame(down: true, mods: 0x03, code: "ArrowRight"))
        XCTAssertEqual(posted.count, 2)
        XCTAssertEqual(posted[0].flags, [.maskNumericPad, .maskSecondaryFn])
        XCTAssertEqual(posted[1].flags, [.maskShift, .maskControl, .maskNumericPad, .maskSecondaryFn])
    }

    @MainActor
    func testKeyClassificationOrdinaryModifiersAndUntrustedBits() {
        var posted: [CGEvent] = []
        let session = PlatformInputSession(bounds: CGRect(x: 0, y: 0, width: 1001, height: 1001)) {
            posted.append($0)
        }

        session.handle(Self.makeKeyFrame(down: true, mods: 0x00, code: "KeyA"))
        session.handle(Self.makeKeyFrame(down: true, mods: 0x02, code: "KeyA"))
        session.handle(Self.makeKeyFrame(down: true, mods: 0x00, code: "F11"))
        session.handle(Self.makeKeyFrame(down: true, mods: 0x00, code: "Numpad0"))
        session.handle(Self.makeKeyFrame(down: true, mods: 0x00, code: "Insert"))
        session.handle(Self.makeKeyFrame(down: true, mods: 0xE0, code: "KeyA"))

        XCTAssertEqual(posted.count, 6)
        XCTAssertEqual(posted[0].flags, [])
        XCTAssertEqual(posted[1].flags, [.maskControl])
        XCTAssertEqual(posted[2].flags, [.maskSecondaryFn])
        XCTAssertEqual(posted[3].flags, [.maskNumericPad])
        XCTAssertEqual(posted[4].flags, [.maskHelp, .maskSecondaryFn])
        XCTAssertEqual(posted[5].flags, [])

        posted.removeAll()
        session.handle(Self.makeKeyFrame(down: true, mods: 0x02, code: "ControlLeft"))
        session.handle(Self.makeKeyFrame(down: false, mods: 0x00, code: "ControlLeft"))
        session.handle(Self.makeKeyFrame(down: true, mods: 0x00, code: "Fn"))
        session.handle(Self.makeKeyFrame(down: false, mods: 0x00, code: "Fn"))
        XCTAssertEqual(posted.count, 4)
        XCTAssertEqual(posted[0].type, .flagsChanged)
        XCTAssertEqual(posted[0].flags, [.maskControl, CGEventFlags(rawValue: 0x01)])
        XCTAssertEqual(posted[1].type, .flagsChanged)
        XCTAssertEqual(posted[1].flags, [])
        XCTAssertEqual(posted[2].type, .flagsChanged)
        XCTAssertEqual(posted[2].flags, [.maskSecondaryFn])
        XCTAssertEqual(posted[3].type, .flagsChanged)
        XCTAssertEqual(posted[3].flags, [])
    }

    @MainActor
    func testBinaryFramesPostTheirEvents() {
        var posted: [CGEvent] = []
        let session = PlatformInputSession(bounds: CGRect(x: 10, y: 20, width: 1001, height: 501)) {
            posted.append($0)
        }

        session.handle(Self.makeMoveFrame(mods: 0x05, x: 0x8000, y: 0x4000, seq: 101))
        XCTAssertEqual(posted.map(\.type), [.mouseMoved])
        XCTAssertEqual(posted[0].location.x, 10.0 + Double(0x8000) / 65535.0 * 1000.0, accuracy: 0.5)
        XCTAssertEqual(posted[0].location.y, 20.0 + Double(0x4000) / 65535.0 * 500.0, accuracy: 0.5)
        XCTAssertEqual(posted[0].flags, [.maskShift, .maskAlternate])

        // Each button drags as itself.
        var seq: UInt32 = 102
        for (button, types) in [
            (UInt8(0), [CGEventType.leftMouseDown, .leftMouseDragged, .leftMouseUp]),
            (UInt8(2), [.rightMouseDown, .rightMouseDragged, .rightMouseUp]),
            (UInt8(1), [.otherMouseDown, .otherMouseDragged, .otherMouseUp]),
        ] {
            posted.removeAll()
            session.handle(Self.makeButtonFrame(down: true, button: button, x: 0x4000, y: 0xC000, seq: seq))
            session.handle(Self.makeMoveFrame(x: 0x6000, y: 0xC000, seq: seq + 1))
            session.handle(Self.makeButtonFrame(down: false, button: button, x: 0x6000, y: 0xC000, seq: seq + 2))
            XCTAssertEqual(posted.map(\.type), types)
            seq += 3
        }

        // Two quick clicks in one place are a double click.
        posted.removeAll()
        for down in [true, false, true, false] {
            session.handle(Self.makeButtonFrame(down: down, button: 0, x: 0x5000, y: 0x5000, seq: seq))
            seq += 1
        }
        XCTAssertEqual(posted.map { $0.getIntegerValueField(.mouseEventClickState) }, [1, 1, 2, 2])

        posted.removeAll()
        session.handle(Self.makeKeyFrame(down: true, mods: 0x09, isRepeat: true, code: "KeyA"))
        session.handle(Self.makeKeyFrame(down: false, mods: 0x00, isRepeat: false, code: "Enter"))
        XCTAssertEqual(posted.map(\.type), [.keyDown, .keyUp])
        XCTAssertEqual(posted.map { $0.getIntegerValueField(.keyboardEventKeycode) }, [0x00, 0x24])
        XCTAssertEqual(posted[0].getIntegerValueField(.keyboardEventAutorepeat), 1)
        XCTAssertEqual(posted[0].flags, [.maskShift, .maskCommand])

        // Unknown and cut-off frames do nothing.
        posted.removeAll()
        for frame in [Data(), Data([0x07, 0, 0, 0, 0]), Data([0x01, 0, 0])] { session.handle(frame) }
        XCTAssertTrue(posted.isEmpty)
    }

    @MainActor
    func testKeysThatSwitchTheInputSourceDoItOncePerPress() {
        var switches: [String] = []
        func post(_ code: String, switching: Bool) -> [CGEvent] {
            var posted: [CGEvent] = []
            switches = []
            let session = PlatformInputSession(bounds: .zero, switchInputSource: { code, done in
                switches.append(code)
                done(switching)
            }) { posted.append($0) }
            for _ in 0..<2 {
                for down in [true, false] {
                    session.handle(Self.makeKeyFrame(down: down, mods: 16, code: code))
                }
            }
            return posted
        }

        // Lang1 is the Korean/English key, which the web page calls HangulMode.
        for (code, name, key, types) in [
            ("CapsLock", "CapsLock", Int64(0x39), [CGEventType.flagsChanged, .flagsChanged]),
            ("Lang1", "Lang1", Int64(0x68), [.keyDown, .keyUp]),
            ("HangulMode", "Lang1", Int64(0x68), [.keyDown, .keyUp]),
        ] {
            // Switched: once per press, and no key is posted.
            XCTAssertTrue(post(code, switching: true).isEmpty)
            XCTAssertEqual(switches, [name, name], code)
            // Not a switching key on this Mac: posted as itself, as before.
            let plain = post(code, switching: false)
            XCTAssertEqual(plain.map(\.type), types + types)
            XCTAssertTrue(plain.allSatisfy { $0.getIntegerValueField(.keyboardEventKeycode) == key })
        }
    }

    @MainActor
    func testTheKoreanEnglishKeySwitchesOnceUnderEitherName() {
        for (pressedAs, releasedAs) in [("HangulMode", "HangulMode"), ("HangulMode", "Lang1"), ("Lang1", "HangulMode")] {
            var posted: [CGEvent] = []
            var finish: [@Sendable (Bool) -> Void] = []
            let session = PlatformInputSession(bounds: .zero, switchInputSource: { finish.append($1) }) { posted.append($0) }
            // Held down until it repeats, and let go before the app has switched.
            session.handle(Self.makeKeyFrame(down: true, code: pressedAs))
            session.handle(Self.makeKeyFrame(down: true, isRepeat: true, code: pressedAs))
            session.handle(Self.makeKeyFrame(down: false, code: releasedAs))
            session.handle(Self.makeKeyFrame(down: true, code: "KeyA"))
            XCTAssertEqual(finish.count, 1)
            XCTAssertTrue(posted.isEmpty)
            finish[0](true)
            XCTAssertEqual(finish.count, 1, "\(pressedAs), \(releasedAs)")
            // Neither a key nor a shortcut of macOS is entered for it, which would switch again.
            XCTAssertEqual(posted.map { $0.getIntegerValueField(.keyboardEventKeycode) }, [0x00])
            XCTAssertEqual(posted.map(\.type), [.keyDown])
        }
    }

    @MainActor
    func testKoreanEnglishKeyNeedsAKoreanSource() {
        XCTAssertTrue(InputSourceSwitcher.hasKoreanEnglishKey(languages: ["en", "ko"]))
        XCTAssertFalse(InputSourceSwitcher.hasKoreanEnglishKey(languages: ["en", "fr"]))
        // A Japanese keyboard has its Kana key there.
        XCTAssertFalse(InputSourceSwitcher.hasKoreanEnglishKey(languages: ["en", "ja"]))
        XCTAssertFalse(InputSourceSwitcher.hasKoreanEnglishKey(languages: ["en", "ko", "ja"]))
    }

    @MainActor
    func testWhereTheSwitchingKeysLead() {
        typealias Source = InputSourceSwitcher.Source
        let abc = Source(id: "abc", isLatin: true, language: "en"), russian = Source(id: "russian", isLatin: false, language: "ru")
        let korean = Source(id: "2set", isLatin: false, language: "ko"), other = Source(id: "3set", isLatin: false, language: "ko")
        let kana = Source(id: "kana", isLatin: false, language: "ja")
        func target(_ code: String, from current: Source, among sources: [Source],
                    capsLock: Bool = false, last: String? = nil) -> InputSourceSwitcher.Target? {
            InputSourceSwitcher.target(of: code, from: current, among: sources, capsLockSwitches: capsLock, last: last)
        }

        // The Korean/English key does not ask for the Caps Lock setting, and leads to Korean only.
        for capsLock in [false, true] {
            XCTAssertEqual(target("Lang1", from: abc, among: [abc, russian, korean], capsLock: capsLock), .other("2set"))
            XCTAssertEqual(target("Lang1", from: korean, among: [abc, russian, korean], capsLock: capsLock), .latin)
        }
        XCTAssertEqual(target("Lang1", from: abc, among: [abc, korean, other], last: "3set"), .other("3set"))
        XCTAssertEqual(target("Lang1", from: abc, among: [abc, russian, korean], last: "russian"), .other("2set"))
        // It is an ordinary key without Korean, and with Japanese.
        XCTAssertNil(target("Lang1", from: abc, among: [abc, russian], capsLock: true))
        XCTAssertNil(target("Lang1", from: abc, among: [abc, korean, kana], capsLock: true))

        // Caps Lock leads to any source that is not Latin, if the setting is on.
        XCTAssertNil(target("CapsLock", from: abc, among: [abc, korean]))
        XCTAssertEqual(target("CapsLock", from: abc, among: [abc, russian, korean], capsLock: true), .other("russian"))
        XCTAssertEqual(target("CapsLock", from: abc, among: [abc, russian, korean], capsLock: true, last: "2set"), .other("2set"))
        XCTAssertEqual(target("CapsLock", from: russian, among: [abc, russian], capsLock: true), .latin)
        XCTAssertNil(target("CapsLock", from: abc, among: [abc], capsLock: true))
    }

    /// What macOS says of the sources it comes with, whether they are switched on or not.
    @MainActor
    func testLanguagesOfTheSourcesOfMacOS() throws {
        for (id, isLatin, language) in [
            ("com.apple.keylayout.ABC", true, "en"),
            ("com.apple.inputmethod.Korean.2SetKorean", false, "ko"),
            ("com.apple.inputmethod.Kotoeri.RomajiTyping.Japanese", false, "ja"),
        ] {
            let filter = [kTISPropertyInputSourceID as String: id] as CFDictionary
            let found = try XCTUnwrap(TISCreateInputSourceList(filter, true)?.takeRetainedValue() as? [TISInputSource])
            let source = InputSourceSwitcher.source(try XCTUnwrap(found.first))
            XCTAssertEqual(source.language, language, id)
            XCTAssertEqual(source.isLatin, isLatin, id)
        }
    }

    @MainActor
    func testInputWaitsForTheInputSourceInOrder() {
        var posted: [CGEvent] = []
        var finish: [@Sendable (Bool) -> Void] = []
        let session = PlatformInputSession(bounds: CGRect(x: 0, y: 0, width: 100, height: 100),
                                           switchInputSource: { finish.append($1) }) { posted.append($0) }
        func press(_ code: String) {
            session.handle(Self.makeKeyFrame(down: true, mods: 0, code: code))
            session.handle(Self.makeKeyFrame(down: false, mods: 0, code: code))
        }
        let move = Data([0x01, 0, 0, 0x40, 0, 0x40, 0, 0, 0, 0])
        press("CapsLock")
        XCTAssertEqual(finish.count, 1)
        press("KeyA")
        XCTAssertTrue(posted.isEmpty)
        // Behind the waiting key now: the pointer must not overtake it.
        session.handle(move)
        XCTAssertTrue(posted.isEmpty)
        press("CapsLock")
        press("KeyB")
        finish[0](true)
        XCTAssertEqual(posted.map(\.type), [.keyDown, .keyUp, .mouseMoved])
        XCTAssertEqual(finish.count, 2, "the second press switches after what came before it")
        finish[1](true)
        XCTAssertEqual(posted.count, 5)
        XCTAssertEqual(posted.last?.getIntegerValueField(.keyboardEventKeycode), 0x0B)

        // Nothing waits: the pointer moves on. What waits is dropped when all is released.
        posted.removeAll()
        press("CapsLock") // its release waits
        session.releaseHeld()
        session.handle(move)
        XCTAssertEqual(posted.map(\.type), [.mouseMoved])
        press("KeyA")
        session.releaseHeld()
        finish[2](true)
        XCTAssertEqual(posted.count, 1)
        press("KeyA")
        XCTAssertEqual(posted.count, 3)

        // Not a switching key here: Caps Lock itself comes first, then what waited for it.
        posted.removeAll()
        press("CapsLock")
        press("KeyA")
        finish[3](false)
        XCTAssertEqual(posted.map { $0.getIntegerValueField(.keyboardEventKeycode) }, [0x39, 0x39, 0x00, 0x00])
        // Released meanwhile: it must not be pressed afterwards, since nothing would release it.
        posted.removeAll()
        press("CapsLock")
        session.releaseHeld()
        finish[4](false)
        XCTAssertTrue(posted.isEmpty)
    }

    @MainActor
    func testHeldMediaKeysAreReleased() throws {
        var posted: [CGEvent] = []
        let session = PlatformInputSession(bounds: .zero) { posted.append($0) }
        session.handle(Self.makeKeyFrame(down: true, mods: 0, code: "MediaTrackNext"))
        session.handle(Self.makeKeyFrame(down: true, mods: 0, code: "AudioVolumeUp"))
        session.handle(Self.makeKeyFrame(down: false, mods: 0, code: "AudioVolumeUp"))
        posted.removeAll()
        session.releaseHeld()
        XCTAssertEqual(posted.count, 1, "only the key still held")
        let event = try XCTUnwrap(posted.first.flatMap { NSEvent(cgEvent: $0) })
        XCTAssertEqual(event.data1 >> 16, 17)
        XCTAssertEqual((event.data1 >> 8) & 0xFF, 0x0B)
        session.releaseHeld()
        XCTAssertEqual(posted.count, 1)
    }

    @MainActor
    func testNoKeyIsLost() throws {
        var posted: [CGEvent] = []
        let session = PlatformInputSession(bounds: .zero) { posted.append($0) }
        func press(_ code: String) {
            posted.removeAll()
            session.handle(Self.makeKeyFrame(down: true, mods: 0, code: code))
            session.handle(Self.makeKeyFrame(down: false, mods: 0, code: code))
        }
        for key in 0...255 {
            press("MacKey\(key)")
            XCTAssertEqual(posted.map { $0.getIntegerValueField(.keyboardEventKeycode) }, [Int64(key), Int64(key)])
        }
        let named = [("AudioVolumeUp", 0), ("AudioVolumeDown", 1), ("AudioVolumeMute", 7),
                     ("MediaPlayPause", 16), ("MediaTrackNext", 17), ("MediaTrackPrevious", 18)]
        for (code, key) in named + (0...31).map({ ("MacMediaKey\($0)", $0) }) {
            press(code)
            let events = try posted.map { try XCTUnwrap(NSEvent(cgEvent: $0)) }
            XCTAssertEqual(events.map(\.type), [.systemDefined, .systemDefined], code)
            XCTAssertEqual(events.map { ($0.data1 >> 8) & 0xFFFFFF }, [(key << 8) | 0x0A, (key << 8) | 0x0B], code)
        }
        for code in ["MacKey", "MacKey256", "MacKey-1", "MacMediaKey999", "Unknown"] {
            press(code)
            XCTAssertTrue(posted.isEmpty, code)
        }
    }

    @MainActor
    func testSideMouseButtonsBinaryDragAndRelease() {
        var posted: [CGEvent] = []
        let session = PlatformInputSession(bounds: CGRect(x: 0, y: 0, width: 1001, height: 1001)) {
            posted.append($0)
        }

        for button: UInt8 in [3, 4] {
            posted.removeAll()
            session.handle(Self.makeButtonFrame(down: true, button: button, x: 0x8000, y: 0x8000, seq: 0))
            session.handle(Self.makeMoveFrame(x: 0x9000, y: 0x9000, seq: 0))
            session.handle(Self.makeButtonFrame(down: false, button: button, x: 0x9000, y: 0x9000, seq: 0))
            XCTAssertEqual(posted.count, 3)
            XCTAssertEqual(posted[0].type, .otherMouseDown)
            XCTAssertEqual(posted[0].getIntegerValueField(.mouseEventButtonNumber), Int64(button))
            XCTAssertEqual(posted[1].type, .otherMouseDragged)
            XCTAssertEqual(posted[1].getIntegerValueField(.mouseEventButtonNumber), Int64(button))
            XCTAssertEqual(posted[2].type, .otherMouseUp)
            XCTAssertEqual(posted[2].getIntegerValueField(.mouseEventButtonNumber), Int64(button))
        }

        posted.removeAll()
        session.handle(Self.makeButtonFrame(down: true, button: 5, x: 0x8000, y: 0x8000, seq: 0))
        XCTAssertTrue(posted.isEmpty)

        session.handle(Self.makeButtonFrame(down: true, button: 3, x: 0x8000, y: 0x8000, seq: 0))
        session.handle(Self.makeButtonFrame(down: true, button: 4, x: 0x8000, y: 0x8000, seq: 0))
        posted.removeAll()
        session.releaseHeld()
        XCTAssertEqual(posted.count, 2)
        XCTAssertEqual(posted[0].type, .otherMouseUp)
        XCTAssertEqual(posted[0].getIntegerValueField(.mouseEventButtonNumber), 3)
        XCTAssertEqual(posted[1].type, .otherMouseUp)
        XCTAssertEqual(posted[1].getIntegerValueField(.mouseEventButtonNumber), 4)
    }

    @MainActor
    func testResolvePointerMoveEdgeSnappingAndDeltas() {
        let bounds = CGRect(x: 100, y: 50, width: 1440, height: 900)

        let interior = PlatformInputSession.resolvePointerMove(
            point: CGPoint(x: 520, y: 310),
            normalizedX: (520 - bounds.minX) / (bounds.width - 1),
            normalizedY: (310 - bounds.minY) / (bounds.height - 1),
            previous: CGPoint(x: 500, y: 300),
            bounds: bounds
        )
        XCTAssertEqual(interior.point, CGPoint(x: 520, y: 310))
        XCTAssertEqual(interior.deltaX, 20)
        XCTAssertEqual(interior.deltaY, 10)

        let bottom = PlatformInputSession.resolvePointerMove(
            point: CGPoint(x: 520, y: bounds.maxY - 1),
            normalizedX: 0.5,
            normalizedY: 1.0,
            previous: CGPoint(x: 520, y: bounds.maxY - 1),
            bounds: bounds
        )
        XCTAssertEqual(bottom.point, CGPoint(x: 520, y: bounds.maxY - 1))
        XCTAssertEqual(bottom.deltaX, 0)
        XCTAssertEqual(bottom.deltaY, 4)

        let left = PlatformInputSession.resolvePointerMove(
            point: CGPoint(x: bounds.minX, y: 400),
            normalizedX: 0.0,
            normalizedY: 0.5,
            previous: CGPoint(x: bounds.minX, y: 400),
            bounds: bounds
        )
        XCTAssertEqual(left.point, CGPoint(x: bounds.minX, y: 400))
        XCTAssertEqual(left.deltaX, -4)
        XCTAssertEqual(left.deltaY, 0)

        let right = PlatformInputSession.resolvePointerMove(
            point: CGPoint(x: bounds.maxX - 1, y: 400),
            normalizedX: 1.0,
            normalizedY: 0.5,
            previous: CGPoint(x: bounds.maxX - 1, y: 400),
            bounds: bounds
        )
        XCTAssertEqual(right.point, CGPoint(x: bounds.maxX - 1, y: 400))
        XCTAssertEqual(right.deltaX, 4)
        XCTAssertEqual(right.deltaY, 0)

        let inwardFromLeft = PlatformInputSession.resolvePointerMove(
            point: CGPoint(x: bounds.minX + 1.4, y: 400),
            normalizedX: 1.4 / (bounds.width - 1),
            normalizedY: 0.5,
            previous: CGPoint(x: bounds.minX, y: 400),
            bounds: bounds
        )
        XCTAssertEqual(inwardFromLeft.point, CGPoint(x: bounds.minX + 1.4, y: 400))
        XCTAssertEqual(inwardFromLeft.deltaX, 1)
        XCTAssertEqual(inwardFromLeft.deltaY, 0)

        let inwardFromBottom = PlatformInputSession.resolvePointerMove(
            point: CGPoint(x: 520, y: bounds.maxY - 2),
            normalizedX: 0.5,
            normalizedY: (bounds.height - 2) / (bounds.height - 1),
            previous: CGPoint(x: 520, y: bounds.maxY - 1),
            bounds: bounds
        )
        XCTAssertEqual(inwardFromBottom.point, CGPoint(x: 520, y: bounds.maxY - 2))
        XCTAssertEqual(inwardFromBottom.deltaX, 0)
        XCTAssertEqual(inwardFromBottom.deltaY, -1)

        var posted: [CGEvent] = []
        let session = PlatformInputSession(bounds: bounds) { posted.append($0) }
        session.handle(Self.makeMoveFrame(x: 0x8000, y: 0xFFFF, seq: 1))
        session.handle(Self.makeMoveFrame(x: 0x8000, y: 0xFFFF, seq: 2))
        XCTAssertEqual(posted.count, 2)
        XCTAssertEqual(posted[1].type, .mouseMoved)
        XCTAssertEqual(posted[1].location.y, bounds.maxY - 1, accuracy: 0.01)
        XCTAssertEqual(posted[1].getIntegerValueField(.mouseEventDeltaY), 4)
    }

    @MainActor
    func testContextMenuAndIntlHashKeyCodeMapping() {
        var posted: [CGEvent] = []
        let session = PlatformInputSession(bounds: CGRect(x: 0, y: 0, width: 1001, height: 1001)) {
            posted.append($0)
        }
        for (code, expected) in [
            ("ContextMenu", Int64(0x6E)),
            ("IntlHash", Int64(0x2A)),
            ("Backslash", Int64(0x2A)),
            ("Lang1", Int64(0x68)),
            ("Lang2", Int64(0x66)),
            ("KanaMode", Int64(0x68)),
            ("Convert", Int64(0x68)),
            ("NonConvert", Int64(0x66)),
        ] {
            posted.removeAll()
            session.handle(Self.makeKeyFrame(down: true, code: code))
            session.handle(Self.makeKeyFrame(down: false, code: code))
            XCTAssertEqual(posted.count, 2)
            XCTAssertEqual(posted[0].type, .keyDown)
            XCTAssertEqual(posted[1].type, .keyUp)
            XCTAssertEqual(posted[0].getIntegerValueField(.keyboardEventKeycode), expected)
            XCTAssertEqual(posted[1].getIntegerValueField(.keyboardEventKeycode), expected)
        }
    }

    @MainActor
    func testForceQuitGoesToTheHIDSystem() {
        var works = true
        var entered: [String] = []
        var posted: [CGEvent] = []
        let session = PlatformInputSession(bounds: .zero, postSystemKey: { key, down, flags in
            guard works else { return false }
            entered.append("\(key) \(down) \(String(flags.rawValue, radix: 16))")
            return true
        }) { posted.append($0) }
        func escape(_ down: Bool, _ mods: UInt8) {
            session.handle(Self.makeKeyFrame(down: down, mods: mods, code: "Escape"))
        }
        session.handle(Self.makeKeyFrame(down: true, mods: 0x04, code: "AltLeft"))
        session.handle(Self.makeKeyFrame(down: true, mods: 0x0C, code: "MetaLeft"))
        posted.removeAll()
        // Released with the modifiers already up: still where it was pressed.
        escape(true, 0x0C)
        escape(false, 0)
        XCTAssertEqual(entered, ["53 true 180000", "53 false 0"])
        XCTAssertTrue(posted.isEmpty)

        // Escape with less than both, and when the HID system refuses, is a key like any other.
        escape(true, 0x08)
        escape(false, 0x08)
        works = false
        escape(true, 0x0C)
        escape(false, 0x0C)
        XCTAssertEqual(entered.count, 2)
        XCTAssertEqual(posted.map(\.type), [.keyDown, .keyUp, .keyDown, .keyUp])
    }

    @MainActor
    func testEveryNamedKeyHasAUsage() {
        for code in PlatformInputSession.keyCodes.keys where PlatformInputSession.mediaKey(for: code) == nil {
            XCTAssertNotNil(HardwareKeyEvent.usage(of: code), code)
        }
        XCTAssertEqual(HardwareKeyEvent.usage(of: "KeyZ"), .init(7, 0x1D))
        XCTAssertEqual(HardwareKeyEvent.usage(of: "Digit0"), .init(7, 0x27))
        XCTAssertEqual(HardwareKeyEvent.usage(of: "F12"), .init(7, 0x45))
        XCTAssertEqual(HardwareKeyEvent.usage(of: "ArrowUp"), .init(7, 0x52))
        XCTAssertEqual(HardwareKeyEvent.usage(of: "NumpadDecimal"), .init(7, 0x63))
        XCTAssertEqual(HardwareKeyEvent.usage(of: "F20"), .init(7, 0x6F))
        XCTAssertEqual(HardwareKeyEvent.usage(of: "MetaRight"), .init(7, 0xE7))
    }
}
