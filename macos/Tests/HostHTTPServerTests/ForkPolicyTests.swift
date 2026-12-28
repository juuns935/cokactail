import Darwin
import Foundation
import XCTest
@testable import CokacRemote

/// What this fork keeps off or behind the password, whatever a TailRemote merge brings.
final class ForkPolicyTests: XCTestCase {
    private var root: URL!
    private var settings: URL { root.appendingPathComponent("settings.json") }
    private var uploads: URL { root.appendingPathComponent("uploads") }
    private var server: HostHTTPServer?
    private var runTask: Task<Void, Error>?

    override func setUp() async throws {
        root = FileManager.default.temporaryDirectory.appendingPathComponent("CokacRemote-policy-\(UUID())")
        try FileManager.default.createDirectory(at: uploads, withIntermediateDirectories: true)
        // Nothing here may touch the settings of the Mac the tests run on.
        setenv("COKACREMOTE_SETTINGS_PATH", settings.path, 1)
    }

    override func tearDown() async throws {
        await server?.stop()
        runTask?.cancel()
        unsetenv("COKACREMOTE_SETTINGS_PATH")
        try? FileManager.default.removeItem(at: root)
    }

    /// The server as the app sets it up, reached by Tailscale at mac.ts.net.
    private func startServer(
        _ host: HostController, whileStoring: @escaping @Sendable () async throws -> Void = {}
    ) async throws -> (server: HostHTTPServer, port: UInt16) {
        let transfer = await MainActor.run { PlatformTransfer() }
        let server = HostHTTPServer(
            webRoot: root, port: 0, handler: { await host.handle($0) },
            createUpload: { [uploads] name, destination, path, id, isDirectory, _ in
                let made = try transfer.createUploadFileWithLease(
                    filename: name, destination: destination, relativePath: path, transferId: id,
                    isDirectory: isDirectory, baseDirectoryOverride: uploads)
                try await whileStoring()
                return made
            },
            downloadLookup: { _ in nil }, tailscaleProxyVerifier: { _, _, _ in true },
            passwordSettingsURL: settings
        )
        self.server = server
        await server.setRemoteURL(URL(string: "https://mac.ts.net:7443")!)
        runTask = Task { try await server.run() }
        try await server.waitUntilListening()
        let port = await server.listeningPort
        return (server, try XCTUnwrap(port))
    }

    private func call(
        _ method: String, _ path: String, on port: UInt16, headers: [String: String], body: String = ""
    ) throws -> WireResponse {
        let client = try TCPClient(port: port)
        var lines = ["\(method) \(path) HTTP/1.1", "Connection: close", "Content-Length: \(body.utf8.count)"]
        for (name, value) in headers { lines.append("\(name): \(value)") }
        try client.write(lines.joined(separator: "\r\n") + "\r\n\r\n" + body)
        return try client.response()
    }

    /// Another device on the tailnet, as Tailscale passes its requests on.
    private func remote(_ address: String = "100.64.0.9") -> [String: String] {
        ["Host": "mac.ts.net:7443", "Origin": "https://mac.ts.net:7443", "X-Forwarded-For": address]
    }

    private func signIn(on port: UInt16, from address: String = "100.64.0.9") throws -> [String: String] {
        let reply = try call("POST", "/api/auth/password", on: port, headers: remote(address), body: "correct horse")
        return remote(address).merging(["X-CokacRemote-Session": try XCTUnwrap(reply.json["session"] as? String)]) { $1 }
    }

    private func arrived() throws -> [String] {
        try FileManager.default.contentsOfDirectory(atPath: uploads.path).sorted()
    }

    /// Sends the headers of an upload and its first piece, and leaves the rest to the caller.
    private func beginUpload(_ headers: [String: String], on port: UInt16, path: String = "/api/files/upload") throws -> TCPClient {
        let client = try TCPClient(port: port)
        var lines = ["POST \(path) HTTP/1.1", "Connection: close", "Transfer-Encoding: chunked"]
        for (name, value) in headers { lines.append("\(name): \(value)") }
        // Enough to be written at once.
        try client.write(lines.joined(separator: "\r\n") + "\r\n\r\n186a0\r\n\(String(repeating: "x", count: 100_000))\r\n")
        return client
    }

    private func waitUntil(_ seconds: Double = 5, _ done: () throws -> Bool) async throws -> Bool {
        for _ in 0..<Int(seconds * 100) {
            if try done() { return true }
            try await Task.sleep(for: .milliseconds(10))
        }
        return try done()
    }

    // MARK: - Direct Network

    func testASettingsFileCannotTurnDirectNetworkOn() throws {
        for json in [
            #"{"directNetwork":{"enabled":true,"port":8444,"token":"B4M7N9"}}"#,
            #"{"directNetwork":{"enabled":true}}"#,
            "{}",
        ] {
            try Data(json.utf8).write(to: settings)
            XCTAssertFalse(SettingsStore.loadDirectNetwork().enabled, json)
        }
    }

    func testTheCommandLineCannotTurnDirectNetworkOn() {
        XCTAssertNotEqual(CokacRemoteCLI.runDirect(args: ["on"]), 0)
        XCTAssertNotEqual(CokacRemoteCLI.runDirect(args: ["on", "--port", "8444"]), 0)
        XCTAssertFalse(FileManager.default.fileExists(atPath: settings.path))
    }

    func testTheLocalAPICannotTurnDirectNetworkOn() async throws {
        let host = await MainActor.run { HostController() }
        let (server, port) = try await startServer(host)
        let direct = try XCTUnwrap((UInt16(49_200)...49_400).first { (try? TCPClient(port: $0)) == nil })
        for wired in [false, true] {
            await MainActor.run {
                guard wired else { return }
                host.onDirectConfigChanged = { config, done in
                    Task {
                        do { try await server.configureDirect(config); await done(nil) } catch { await done(error) }
                    }
                }
            }
            let reply = try call("POST", "/api/direct", on: port, headers: [
                "Host": "127.0.0.1:\(port)", "Origin": "http://127.0.0.1:\(port)", "X-CokacRemote-Local": server.localKey,
            ], body: #"{"enabled":true,"port":\#(direct)}"#)
            XCTAssertEqual(reply.status, 403)
            let enabled = await MainActor.run { host.directConfig.enabled }
            XCTAssertFalse(enabled)
            XCTAssertFalse(FileManager.default.fileExists(atPath: settings.path))
            XCTAssertThrowsError(try TCPClient(port: direct), "nothing may listen there")
        }
    }

    func testTheServerRefusesToListenForDirectNetwork() async throws {
        let host = await MainActor.run { HostController() }
        let (server, _) = try await startServer(host)
        let direct = try XCTUnwrap((UInt16(49_401)...49_600).first { (try? TCPClient(port: $0)) == nil })
        do {
            try await server.configureDirect(DirectNetworkConfig(enabled: true, port: direct, token: "B4M7N9"))
            XCTFail("Direct Network started")
        } catch let error as PlatformError {
            XCTAssertEqual(error.status, 403)
        }
        XCTAssertThrowsError(try TCPClient(port: direct), "nothing may listen there")
    }

    // MARK: - Without the password

    /// Asks for every API path that the sources name, wherever it is handled and in whichever way
    /// it is matched, so that one a merge adds or opens is covered too.
    func testOnlyThreeRoutesAreOpenWithoutThePassword() async throws {
        let repository = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
            .appendingPathComponent("../../..").standardizedFileURL
        let sources = repository.appendingPathComponent("macos/Sources/CokacRemote")
        let files = try FileManager.default.subpathsOfDirectory(atPath: sources.path).filter { $0.hasSuffix(".swift") }
            .map { sources.appendingPathComponent($0) } + [repository.appendingPathComponent("shared/auth/PasswordAuth.c")]
        var paths: Set<String> = [], endings: Set<String> = [""]
        for file in files {
            let text = try String(contentsOf: file, encoding: .utf8)
            for match in text.matches(of: #/"(/api/[^"\\]*)/#) { paths.insert(String(match.1)) }
            for match in text.matches(of: #/hasSuffix\("(/[^"\\]+)"\)/#) { endings.insert(String(match.1)) }
        }
        XCTAssertGreaterThan(paths.count, 20)
        // A path that others only begin with stands for all of them.
        paths = Set(paths.flatMap { path in path.hasSuffix("/") ? endings.map { path + "x" + $0 } : [path] })

        let host = await MainActor.run { HostController() }
        let (_, port) = try await startServer(host)
        var open: [String] = []
        for path in paths.sorted() {
            for method in ["DELETE", "GET", "POST", "PUT"] {
                let reply = try call(method, path, on: port, headers: remote(), body: method == "GET" ? "" : "{}")
                // Setting the password is for this Mac only, with or without the old one.
                if reply.status != (path == "/api/password" ? 403 : 401) { open.append("\(method) \(path)") }
            }
        }
        XCTAssertEqual(open, ["GET /api/control-state", "POST /api/control-state", "GET /api/device", "POST /api/wake"])
    }

    /// What answers without the password does not tell this Mac apart for good: TailRemote puts an
    /// identifier that never changes there, for finding hosts on the local network.
    func testTheOpenDeviceRouteHasNoIdentifier() async throws {
        let host = await MainActor.run { HostController() }
        let (server, port) = try await startServer(host)
        let device = try call("GET", "/api/device", on: port, headers: remote())
        XCTAssertEqual(device.status, 200)
        XCTAssertEqual(Set(device.json.keys), ["service", "name", "deviceType", "viewing", "lan"])
        let status = try call("GET", "/api/status", on: port, headers: [
            "Host": "127.0.0.1:\(port)", LocalKeyStore.headerName: server.localKey,
        ])
        XCTAssertEqual(status.status, 200)
        XCTAssertNil(status.json["deviceId"])
        XCTAssertNil(SettingsStore.readDictionary()["deviceId"])
    }

    /// A request whose sign-in ends while its body is on the way is refused, and leaves nothing.
    func testARequestEndsWithItsSignIn() async throws {
        let host = await MainActor.run { HostController() }
        let (server, port) = try await startServer(host)
        let verifier = try XCTUnwrap(RemotePassword.verifier(for: "correct horse"))
        try await server.setPassword(verifier)
        let kinds: [(path: String, headers: [String: String])] = [
            ("/api/files/upload", ["X-Filename": "late"]),
            ("/api/files/upload", ["X-Filename": "late", "X-Entry-Type": "directory"]),
            ("/api/offer", [:]),
        ]
        for kind in kinds {
            for ending in ["nothing", "sign-out", "password change", "sign-out after the last piece"] {
                let label = "\(kind), \(ending)"
                let signedIn = try signIn(on: port)
                let client = try beginUpload(signedIn.merging(kind.headers) { $1 }, on: port, path: kind.path)
                if ending == "sign-out after the last piece" { try client.write("5\r\nhello\r\n") }
                if kind.headers == ["X-Filename": "late"] {
                    let begun = try await waitUntil { try arrived() == ["late"] }
                    XCTAssertTrue(begun, label)
                } else {
                    try await Task.sleep(for: .milliseconds(50))
                }
                if ending == "password change" { try await server.setPassword(verifier) }
                if ending.hasPrefix("sign-out") {
                    XCTAssertEqual(try call("POST", "/api/auth/logout", on: port, headers: signedIn).status, 200)
                }
                if ending != "sign-out after the last piece" { try client.write("5\r\nhello\r\n") }
                try client.write("0\r\n\r\n")
                let reply = try client.response()
                if ending == "nothing" {
                    // The offer is not JSON, so a request that gets this far is refused for that.
                    XCTAssertEqual(reply.status, kind.path == "/api/offer" ? 400 : 200, label)
                    XCTAssertEqual(try arrived(), kind.path == "/api/offer" ? [] : ["late"], label)
                    try? FileManager.default.removeItem(at: uploads.appendingPathComponent("late"))
                } else {
                    XCTAssertEqual(reply.status, 401, label)
                    XCTAssertEqual(reply.json["code"] as? String, "password-required", label)
                    XCTAssertEqual(try arrived(), [], label)
                    try? FileManager.default.removeItem(at: uploads.appendingPathComponent("late"))
                }
            }
        }
    }

    /// A sender that stops sends no piece to check, and could keep the connection open.
    func testAStoppedUploadGoesWithItsSignIn() async throws {
        let host = await MainActor.run { HostController() }
        let (server, port) = try await startServer(host)
        let verifier = try XCTUnwrap(RemotePassword.verifier(for: "correct horse"))
        try await server.setPassword(verifier)

        // Signed in, it may pause for as long as it likes.
        let paused = try beginUpload(try signIn(on: port).merging(["X-Filename": "paused"]) { $1 }, on: port)
        try await Task.sleep(for: .seconds(3))
        try paused.write("0\r\n\r\n")
        XCTAssertEqual(try paused.response().status, 200)
        XCTAssertEqual(try arrived(), ["paused"])

        let stopped = try beginUpload(try signIn(on: port).merging(["X-Filename": "stopped"]) { $1 }, on: port)
        let begun = try await waitUntil { try arrived() == ["paused", "stopped"] }
        XCTAssertTrue(begun)
        try await server.setPassword(verifier)
        let gone = try await waitUntil { try arrived() == ["paused"] }
        XCTAssertTrue(gone, "what had arrived is still there")
        stopped.close()
    }

    /// The answer has to say what is there: a folder that is refused must not have been made.
    func testAFolderIsNotRefusedAfterItWasMade() async throws {
        let host = await MainActor.run { HostController() }
        let go = root.appendingPathComponent("go")
        let (server, port) = try await startServer(host, whileStoring: {
            while !FileManager.default.fileExists(atPath: go.path) { try await Task.sleep(for: .milliseconds(10)) }
        })
        let verifier = try XCTUnwrap(RemotePassword.verifier(for: "correct horse"))
        try await server.setPassword(verifier)
        let client = try beginUpload(
            try signIn(on: port).merging(["X-Filename": "folder", "X-Entry-Type": "directory"]) { $1 }, on: port)
        try client.write("0\r\n\r\n")
        let made = try await waitUntil { try arrived() == ["folder"] }
        XCTAssertTrue(made)
        try await server.setPassword(verifier)
        try Data().write(to: go)
        XCTAssertEqual(try client.response().status, 200)
        XCTAssertEqual(try arrived(), ["folder"])
    }

    func testOnlyWakeRequestsWithoutThePasswordAreLimited() async throws {
        let host = await MainActor.run { HostController() }
        let (server, port) = try await startServer(host)
        try await server.setPassword(try XCTUnwrap(RemotePassword.verifier(for: "correct horse")))
        // "{}" names no device, so no packet leaves this Mac.
        func wake(_ headers: [String: String]) throws -> Int {
            try call("POST", "/api/wake", on: port, headers: headers, body: "{}").status
        }
        let viewer = try signIn(on: port)
        for _ in 0..<25 { XCTAssertEqual(try wake(viewer), 400) }
        for _ in 0..<20 { XCTAssertEqual(try wake(remote()), 400) }
        XCTAssertEqual(try wake(remote()), 429)
        // The sign-in of another device does not count, one of its own does.
        XCTAssertEqual(try wake(viewer.merging(remote("100.64.0.10")) { $1 }), 400)
        for _ in 0..<19 { _ = try wake(viewer.merging(remote("100.64.0.10")) { $1 }) }
        XCTAssertEqual(try wake(viewer.merging(remote("100.64.0.10")) { $1 }), 429)
        XCTAssertEqual(try wake(viewer), 400)
        // Neither another host nor this Mac is held up by it.
        XCTAssertEqual(try wake(remote("100.64.0.11")), 400)
        let here = "127.0.0.1:\(port)"
        XCTAssertEqual(try wake(["Host": here, "Origin": "http://\(here)", "X-CokacRemote-Local": server.localKey]), 400)
    }
}
