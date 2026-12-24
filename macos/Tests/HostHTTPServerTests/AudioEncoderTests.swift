import XCTest
@testable import CokacRemote

final class AudioEncoderTests: XCTestCase {
    /// Noise takes the largest packets. All of them must be small enough to be sent, and
    /// none may go missing.
    func testLoudNoiseIsEncodedInPacketsThatCanBeSent() throws {
        let encoder = try XCTUnwrap(AudioToolboxOpusEncoder())
        let frames = 50
        let samples = AudioToolboxOpusEncoder.frameCountPerPacket * 2
        var generator = SystemRandomNumberGenerator()
        var sizes: [Int] = []
        for _ in 0..<frames {
            let pcm = (0..<samples).map { _ in Int16.random(in: .min ... .max, using: &generator) }
            pcm.withUnsafeBufferPointer { buffer in
                encoder.pushPCM(buffer) { _, size in sizes.append(size) }
            }
        }
        XCTAssertGreaterThanOrEqual(sizes.count, frames - 2) // the encoder may hold back the first ones
        XCTAssertLessThanOrEqual(sizes.max() ?? 0, 1200) // TAILRTC_AUDIO_MAX_PAYLOAD
    }
}
