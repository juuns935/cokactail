import Darwin
import Foundation
import XCTest
@testable import CokacRemote

final class OldRootPartsTests: XCTestCase {
    /// What was done, on a Mac in the given state, and whether nothing is left.
    private func run(registered: Bool, job: Bool, daemonAnswers: Bool = true,
                     unregisterFails: Bool = false) -> (steps: [String], done: Bool) {
        var steps: [String] = []
        var job = job
        let done = OldRootParts.remove(
            daemonIsRegistered: { registered },
            jobExists: { job },
            askDaemon: {
                steps.append("ask")
                if daemonAnswers { job = false }
            },
            unregisterDaemon: {
                steps.append("unregister")
                if unregisterFails { throw CocoaError(.featureUnsupported) }
            }
        )
        return (steps, done)
    }

    func testNothingIsDoneOnAMacThatNeverHadThem() {
        let result = run(registered: false, job: false)
        XCTAssertEqual(result.steps, [])
        XCTAssertTrue(result.done)
    }

    func testTheFilesGoBeforeTheDaemonThatDeletesThem() {
        let result = run(registered: true, job: true)
        XCTAssertEqual(result.steps, ["ask", "unregister"])
        XCTAssertTrue(result.done)
        XCTAssertEqual(run(registered: true, job: false).steps, ["unregister"])
    }

    func testTheDaemonStaysWhileTheFilesDo() {
        let result = run(registered: true, job: true, daemonAnswers: false)
        XCTAssertEqual(result.steps, ["ask"])
        XCTAssertFalse(result.done)
        XCTAssertFalse(run(registered: false, job: true).done)
    }

    func testAFailedUnregistrationIsNotReportedAsALeftoverJob() {
        XCTAssertTrue(run(registered: true, job: false, unregisterFails: true).done)
    }

    func testFilesAndFoldersAreDeletedAndMissingOnesIgnored() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("cr-old-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: root) }
        let folder = root.appendingPathComponent("PreLogin.noindex/CokacRemote.app")
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        let file = root.appendingPathComponent("prelogin.json")
        let other = root.appendingPathComponent("settings.json")
        try Data("{}".utf8).write(to: file)
        try Data("{}".utf8).write(to: other)
        OldRootParts.deleteFiles([
            root.appendingPathComponent("missing").path, file.path, folder.deletingLastPathComponent().path,
        ])
        XCTAssertEqual(try FileManager.default.contentsOfDirectory(atPath: root.path), ["settings.json"])
    }

    func testTheOldDaemonIsAskedInItsOwnWords() throws {
        let path = "/tmp/cr-old-\(UInt32.random(in: 10000...99999)).sock"
        defer { unlink(path) }
        let server = Darwin.socket(AF_UNIX, SOCK_STREAM, 0)
        defer { Darwin.close(server) }
        var address = sockaddr_un()
        address.sun_family = sa_family_t(AF_UNIX)
        let capacity = MemoryLayout.size(ofValue: address.sun_path)
        _ = withUnsafeMutablePointer(to: &address.sun_path.0) { target in
            path.withCString { strncpy(target, $0, capacity - 1) }
        }
        let bound = withUnsafePointer(to: &address) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                Darwin.bind(server, $0, socklen_t(MemoryLayout<sockaddr_un>.size))
            }
        }
        XCTAssertEqual(bound, 0)
        XCTAssertEqual(Darwin.listen(server, 1), 0)

        let answered = expectation(description: "request received")
        var received = Data()
        DispatchQueue.global().async {
            let client = Darwin.accept(server, nil, nil)
            var byte: UInt8 = 0
            while Darwin.read(client, &byte, 1) == 1, byte != 0x0A { received.append(byte) }
            _ = Darwin.write(client, "{\"ok\":true}\n", 12)
            Darwin.close(client)
            answered.fulfill()
        }
        OldRootParts.askDaemonToDeleteFiles(socketPath: path)
        wait(for: [answered], timeout: 5)
        let request = try XCTUnwrap(JSONSerialization.jsonObject(with: received) as? [String: String])
        XCTAssertEqual(request, ["action": "prelogin", "op": "disable"])

        // No daemon: returns at once.
        OldRootParts.askDaemonToDeleteFiles(socketPath: path + ".none")
    }
}
