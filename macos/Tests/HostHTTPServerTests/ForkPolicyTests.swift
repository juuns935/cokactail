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
    private func startServer(_ host: HostController) async throws -> (server: HostHTTPServer, port: UInt16) {
        let transfer = await MainActor.run { PlatformTransfer() }
        let server = HostHTTPServer(
            webRoot: root, port: 0, handler: { await host.handle($0) },
            createUpload: { [uploads] name, destination, path, id, isDirectory, _ in
                try transfer.createUploadFileWithLease(
                    filename: name, destination: destination, relativePath: path, transferId: id,
                    isDirectory: isDirectory, baseDirectoryOverride: uploads)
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

    /// Takes the routes from the sources, so that one a merge adds is covered too.
    func testOnlyThreeRoutesAreOpenWithoutThePassword() async throws {
        let sources = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
            .appendingPathComponent("../../Sources/CokacRemote").standardizedFileURL
        let pattern = try NSRegularExpression(pattern: #"\("([A-Z]+)", "(/api/[^"]+)"\)"#)
        var routes: Set<String> = ["POST /api/files/upload", "GET /api/files/download", "POST /api/sessions/x", "DELETE /api/sessions/x"]
        for file in ["HostController.swift", "HostControllerRoutes.swift"] {
            let text = try String(contentsOf: sources.appendingPathComponent(file), encoding: .utf8)
            for match in pattern.matches(in: text, range: NSRange(text.startIndex..., in: text)) {
                routes.insert((1...2).map { String(text[Range(match.range(at: $0), in: text)!]) }.joined(separator: " "))
            }
        }
        XCTAssertGreaterThan(routes.count, 15)
        let host = await MainActor.run { HostController() }
        let (_, port) = try await startServer(host)
        var open: [String] = []
        for route in routes.sorted() {
            let parts = route.split(separator: " ").map(String.init)
            let reply = try call(parts[0], parts[1], on: port, headers: [
                "Host": "mac.ts.net:7443", "Origin": "https://mac.ts.net:7443", "X-Forwarded-For": "100.64.0.9",
            ], body: parts[0] == "POST" ? "{}" : "")
            if reply.status != 401 { open.append(route) }
        }
        XCTAssertEqual(open, ["GET /api/control-state", "GET /api/device", "POST /api/control-state", "POST /api/wake"])
    }

    /// A request whose sign-in ends while its body is on the way is refused, and leaves nothing.
    func testARequestEndsWithItsSignIn() async throws {
        let host = await MainActor.run { HostController() }
        let (server, port) = try await startServer(host)
        let verifier = try XCTUnwrap(RemotePassword.verifier(for: "correct horse"))
        try await server.setPassword(verifier)
        let remote = ["Host": "mac.ts.net:7443", "Origin": "https://mac.ts.net:7443", "X-Forwarded-For": "100.64.0.9"]
        func signIn() throws -> [String: String] {
            let reply = try call("POST", "/api/auth/password", on: port, headers: remote, body: "correct horse")
            return remote.merging(["X-CokacRemote-Session": try XCTUnwrap(reply.json["session"] as? String)]) { $1 }
        }
        func arrived() throws -> [String] { try FileManager.default.contentsOfDirectory(atPath: uploads.path).sorted() }

        let kinds: [(path: String, headers: [String: String])] = [
            ("/api/files/upload", ["X-Filename": "late"]),
            ("/api/files/upload", ["X-Filename": "late", "X-Entry-Type": "directory"]),
            ("/api/offer", [:]),
        ]
        for kind in kinds {
            for ending in ["nothing", "sign-out", "password change", "sign-out after the last piece"] {
                let label = "\(kind), \(ending)"
                let signedIn = try signIn()
                let client = try TCPClient(port: port)
                var lines = ["POST \(kind.path) HTTP/1.1", "Connection: close", "Transfer-Encoding: chunked"]
                for (name, value) in signedIn.merging(kind.headers, uniquingKeysWith: { $1 }) { lines.append("\(name): \(value)") }
                // Enough for the first piece to be written before the sign-in ends.
                let piece = String(repeating: "x", count: 100_000)
                try client.write(lines.joined(separator: "\r\n") + "\r\n\r\n186a0\r\n\(piece)\r\n")
                if ending == "sign-out after the last piece" { try client.write("5\r\nhello\r\n") }
                if kind.headers == ["X-Filename": "late"] {
                    for _ in 0..<200 where try arrived().isEmpty { try await Task.sleep(for: .milliseconds(10)) }
                    XCTAssertEqual(try arrived(), ["late"], label)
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

    @MainActor
    func testWakeWithoutThePasswordIsLimitedPerCaller() async {
        let host = HostController()
        // The broadcast address is refused, so no packet leaves this Mac.
        func wake(from ip: String?, local: Bool = false, grant: RemoteGrant? = nil) async -> Int {
            await host.handle(HostRequest(
                method: "POST", path: "/api/wake",
                body: Data(#"{"mac":"AA:BB:CC:DD:EE:01","broadcast":"8.8.8.8"}"#.utf8),
                local: local, direct: false, directToken: nil, clientIP: ip, hostHeader: nil, grant: grant
            )).status
        }
        for _ in 0..<20 {
            let status = await wake(from: "100.64.0.9")
            XCTAssertEqual(status, 400)
        }
        let limited = await wake(from: "100.64.0.9")
        XCTAssertEqual(limited, 429)
        // Others are not held up by it: another host, this Mac, and a viewer that has signed in.
        let other = await wake(from: "100.64.0.10")
        XCTAssertEqual(other, 400)
        let here = await wake(from: nil, local: true)
        XCTAssertEqual(here, 400)
        let viewer = await wake(from: "100.64.0.9", grant: RemoteGrant(store: RemotePassword(record: ""), id: 1))
        XCTAssertEqual(viewer, 400)
    }
}
