import Darwin
import Foundation
import XCTest
@testable import CokacRemote

final class OldRootPartsTests: XCTestCase {
    /// What was done on a Mac in the given state, and how it ended.
    private func run(registered: Bool, files: [OldRootParts.Presence],
                     answer: OldRootParts.Answer = .deleted, after: [OldRootParts.Presence]? = nil,
                     unregisterFails: Bool = false) -> (steps: [String], outcome: OldRootParts.Outcome) {
        var steps: [String] = []
        var current = files
        let outcome = OldRootParts.remove(
            daemonIsRegistered: { registered },
            filePresence: { current },
            askDaemon: {
                steps.append("ask")
                current = after ?? (answer == .deleted ? files.map { _ in .missing } : files)
                return answer
            },
            unregisterDaemon: {
                steps.append("unregister")
                if unregisterFails { throw CocoaError(.featureUnsupported) }
            }
        )
        return (steps, outcome)
    }

    func testNothingIsDoneOnAMacThatNeverHadThem() {
        let result = run(registered: false, files: [.missing, .missing, .missing])
        XCTAssertEqual(result.steps, [])
        XCTAssertEqual(result.outcome, .clean)
    }

    func testTheFilesGoBeforeTheDaemonThatDeletesThem() {
        let result = run(registered: true, files: [.present, .present, .present])
        XCTAssertEqual(result.steps, ["ask", "unregister"])
        XCTAssertEqual(result.outcome, .clean)
        XCTAssertEqual(run(registered: true, files: [.missing, .missing, .missing]).steps, ["unregister"])
    }

    func testTheDaemonStaysWhileAnyFileDoes() {
        // The old daemon deleted the job, then failed on the others.
        let partly = run(registered: true, files: [.present, .present, .present],
                         answer: .failed, after: [.missing, .unreadable, .unreadable])
        XCTAssertEqual(partly.steps, ["ask"])
        XCTAssertEqual(partly.outcome, .filesLeft)
        // The job was already gone at the start.
        let rest = run(registered: true, files: [.missing, .present, .present], answer: .failed)
        XCTAssertEqual(rest.steps, ["ask"])
        XCTAssertEqual(rest.outcome, .filesLeft)
        XCTAssertEqual(run(registered: true, files: [.present, .missing, .missing], answer: .unreachable).outcome, .filesLeft)
        XCTAssertEqual(run(registered: false, files: [.missing, .present, .missing]).outcome, .filesLeft)
    }

    func testAClosedFolderAloneIsNotALeftover() {
        // The folder itself stays behind, and the user cannot look into it.
        let closed: [OldRootParts.Presence] = [.missing, .unreadable, .unreadable]
        XCTAssertEqual(run(registered: false, files: closed).outcome, .clean)
        XCTAssertEqual(run(registered: true, files: closed, answer: .deleted, after: closed).outcome, .clean)
        XCTAssertEqual(run(registered: true, files: closed, answer: .unreachable).steps, ["ask", "unregister"])
    }

    func testAFailedUnregistrationIsReported() {
        guard case .daemonLeft = run(registered: true, files: [.missing], unregisterFails: true).outcome else {
            return XCTFail("the daemon is still registered and nobody was told")
        }
    }

    func testPresenceOfAFile() throws {
        let file = FileManager.default.temporaryDirectory.appendingPathComponent("cr-old-\(UUID().uuidString)")
        XCTAssertEqual(OldRootParts.presence(of: file.path), .missing)
        try Data().write(to: file)
        defer { try? FileManager.default.removeItem(at: file) }
        XCTAssertEqual(OldRootParts.presence(of: file.path), .present)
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
        XCTAssertEqual(OldRootParts.askDaemonToDeleteFiles(socketPath: path), .deleted)
        wait(for: [answered], timeout: 5)
        let request = try XCTUnwrap(JSONSerialization.jsonObject(with: received) as? [String: String])
        XCTAssertEqual(request, ["action": "prelogin", "op": "disable"])

        // No daemon: returns at once.
        XCTAssertEqual(OldRootParts.askDaemonToDeleteFiles(socketPath: path + ".none"), .unreachable)
    }
}
