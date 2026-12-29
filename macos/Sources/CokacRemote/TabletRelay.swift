import CryptoKit
import Foundation
import os
import Security

/// Opens an Android device under the name of this Mac, `https://<this Mac>:<port>`.
///
/// The device can only have a certificate of its own, which every browser would warn about. Tailscale
/// Serve has a proper one for this Mac, but does not lead to other devices. So Serve leads to this
/// relay, and the relay to the one device that the user has accepted here. It passes on the sign-in and
/// the signaling; picture and sound go straight between the viewer and the device. The page is this
/// Mac's own: what runs under its name can read what browsers keep for that name.
actor TabletRelay {
    /// The device, as the user has accepted it. A request has no say in any of this.
    struct Tablet: Equatable, Sendable {
        var name: String
        var address: String
        /// Of its public key, which stays the same when the device renews its certificate.
        var key: String
        /// Where viewers find it on this Mac.
        var port: Int
    }

    /// Why a request did not get to the device.
    enum Trouble: Error {
        case otherKey, notShared, silent

        init(_ error: Error?) {
            switch error {
            case is PeerHTTP.Untrusted: self = .otherKey
            case let error as URLError where error.code == .cannotConnectToHost: self = .notShared
            default: self = .silent
            }
        }

        func text(_ name: String, korean: Bool) -> String {
            switch self {
            case .otherKey: korean
                ? "이 주소의 기기가 Mac에서 확인해 둔 것과 다른 열쇠를 보여 주어 아무것도 보내지 않았습니다. \(name)에 CokacRemote Host를 다시 설치했다면, Mac의 CokacRemote 메뉴에서 ‘안드로이드 기기…’를 열어 연결을 끄고 다시 설정하세요."
                : "The device at this address showed a different key from the one that was accepted on the Mac, so nothing was sent to it. If CokacRemote Host was installed again on \(name), open “Android Device…” in the CokacRemote menu of the Mac, turn the connection off and set it up again."
            case .notShared: korean
                ? "\(name)은(는) 켜져 있지만 화면을 공유하고 있지 않습니다. 그 기기에서 CokacRemote Host를 열고 공유를 시작하세요."
                : "\(name) is on, but its screen is not shared. Open CokacRemote Host on it and start sharing."
            case .silent: korean
                ? "\(name)이(가) 응답하지 않습니다. 꺼져 있거나 Tailscale에 연결되어 있지 않을 수 있습니다. 켜져 있다면 그 기기에서 CokacRemote Host를 열어 공유 중인지 확인하세요."
                : "\(name) does not answer. It may be turned off or not connected to Tailscale. If it is on, open CokacRemote Host on it and see whether the screen is shared."
            }
        }
    }

    static let localPort: UInt16 = 17582
    static let defaultPort = 7444
    private static let maxBody = 512 * 1024 // As on the device.

    private struct Way: Sendable {
        let origin: String
        let tablet: Tablet
        let http: PeerHTTP
    }

    private let webRoot: URL
    private let settingsURL: URL
    private let localPort: UInt16
    private let tabletPort: Int
    private let timeout: TimeInterval
    private let accessLog: AccessLog?
    private let tailscale: @Sendable () throws -> String
    private let isProxy: HostHTTPServer.TailscaleProxyVerifier
    private let guardCommand: [String]
    private(set) var server: TailHTTPServer?
    private var guardian: (process: Process, input: Pipe)?
    private var quitting = false
    /// Outside of the actor, which waits for Tailscale's command at times. Viewers need not.
    private let way = OSAllocatedUnfairLock<Way?>(initialState: nil)
    /// The password of this Mac, with a limit of its own on attempts here.
    private let own = RemotePassword(record: "")
    private let ownRecord = OSAllocatedUnfairLock(initialState: "")

    init(
        webRoot: URL, settingsURL: URL = SettingsStore.defaultURL, localPort: UInt16 = TabletRelay.localPort,
        tabletPort: Int = TSAccess.remotePort, timeout: TimeInterval = 12, accessLog: AccessLog? = nil,
        tailscale: @escaping @Sendable () throws -> String = { try TSAccess.cachedExecutable() },
        isProxy: @escaping HostHTTPServer.TailscaleProxyVerifier = {
            TailscaleProxyPeer.isTrustedLoopbackProxy(clientIP: $0, clientPort: $1, serverPort: $2)
        },
        guardCommand: [String] = [Bundle.main.executablePath ?? CommandLine.arguments[0], TabletRelay.guardArgument]
    ) {
        self.webRoot = webRoot
        self.settingsURL = settingsURL
        self.localPort = localPort
        self.tabletPort = tabletPort
        self.timeout = timeout
        self.accessLog = accessLog
        self.tailscale = tailscale
        self.isProxy = isProxy
        self.guardCommand = guardCommand
    }

    // MARK: - On and off

    /// Nil while the relay is off, as it is until the user turns it on.
    var tablet: Tablet? {
        guard let saved = SettingsStore.readDictionary(from: settingsURL)["tabletRelay"] as? [String: Any],
              let name = saved["name"] as? String, let address = saved["address"] as? String,
              let key = saved["key"] as? String, let port = saved["port"] as? Int else { return nil }
        return Tablet(name: name, address: address, key: key, port: port)
    }

    var listeningPort: UInt16? { get async { await server?.listeningPort } }

    func turnOn(_ next: Tablet, macHost: String) async throws {
        guard let port = UInt16(exactly: next.port), DirectNetworkConfig.isValidPort(port), port != localPort else {
            throw PlatformError("The port must be between 1024 and 65535, and not 7443, 17581 or \(localPort).", status: 400)
        }
        let before = tablet
        try save(next)
        do {
            try await sync(macHost: macHost)
        } catch {
            try save(before)
            try? await sync(macHost: macHost)
            throw error
        }
        accessLog?.record("tablet-relay-on", ["tablet": next.name, "address": next.address, "port": "\(next.port)"])
    }

    func turnOff() async throws {
        try save(nil)
        accessLog?.record("tablet-relay-off")
        try await end()
    }

    /// Does what the settings say. Called whenever this Mac has found itself on Tailscale.
    func sync(macHost: String) async throws {
        guard tablet != nil else { return try await end() }
        try startGuard()
        try await listen()
        // It may have been turned off meanwhile. From here on nothing else comes between.
        guard let tablet, server != nil, !quitting else { return }
        try dropRoute()
        try TSAccess.addServeRoute(cli: tailscale(), host: macHost, remotePort: tablet.port, localPort: localPort) {
            try SettingsStore.update(at: settingsURL) { $0["tabletRelayRoute"] = tablet.port }
        }
        let origin = "https://\(macHost.lowercased()):\(tablet.port)"
        let old = way.withLock { $0 }
        guard old?.tablet != tablet || old?.origin != origin else { return }
        old?.http.close()
        let next = Way(origin: origin, tablet: tablet, http: PeerHTTP(maxResponseBytes: Self.maxBody) { Self.keyPrint($0) == tablet.key })
        way.withLock { $0 = next }
    }

    /// Lets nobody through any more, but keeps the local port for as long as the route leads to it.
    private func end() async throws {
        closeWay()
        try dropRoute()
        endGuard()
        await stop()
    }

    private func closeWay() {
        way.withLock { way in
            way?.http.close()
            way = nil
        }
    }

    func stop() async {
        closeWay()
        let old = server
        server = nil
        await old?.stop()
    }

    private func listen() async throws {
        if let server {
            try? await server.waitUntilListening()
            if await server.listeningPort != nil { return }
            // It has failed.
            if self.server === server { self.server = nil }
            await server.stop()
        }
        // Someone else may have been here while this waited.
        guard server == nil, tablet != nil else { return }
        let next = TailHTTPServer(host: "127.0.0.1", port: localPort)
        server = next
        Task { [weak self] in
            try? await next.run { [weak self] in await self?.answer($0) ?? .error("Not available.", status: 503) }
            await self?.ended(next)
        }
        do {
            try await next.waitUntilListening()
        } catch {
            ended(next)
            throw error
        }
    }

    /// Without being asked to. Another program has the port, or can have it now, and must not get what
    /// viewers send here.
    private func ended(_ old: TailHTTPServer) {
        guard server === old else { return }
        server = nil
        try? dropRoute(all: true)
    }

    /// Takes away the route that an earlier setting has left, or `all`, if this relay had made it.
    private func dropRoute(all: Bool = false) throws {
        guard let old = SettingsStore.readDictionary(from: settingsURL)["tabletRelayRoute"] as? Int, all || old != tablet?.port else { return }
        try TSAccess.removeServeRoute(cli: tailscale(), remotePort: old, localPort: localPort)
        try SettingsStore.update(at: settingsURL) { $0["tabletRelayRoute"] = nil }
    }

    private func save(_ tablet: Tablet?) throws {
        try SettingsStore.update(at: settingsURL) { root in
            root["tabletRelay"] = tablet.map { ["name": $0.name, "address": $0.address, "key": $0.key, "port": $0.port] as [String: Any] }
        }
    }

    // MARK: - When the app ends

    // Tailscale keeps the route when the app ends, and would hand passwords to whatever takes the local port
    // then. So the route goes with the app: here if it quits, and if it crashes, by a second process of it.

    static let guardArgument = "--tablet-relay-guard"

    /// Takes the route away while this still has the port. If that fails, the guard goes on trying.
    func quit() {
        quitting = true
        guard guardian != nil else { return }
        try? dropRoute(all: true)
    }

    private func startGuard() throws {
        guard guardian?.process.isRunning != true else { return }
        let process = Process(), input = Pipe()
        process.executableURL = URL(fileURLWithPath: guardCommand[0])
        process.arguments = Array(guardCommand.dropFirst())
        process.standardInput = input
        process.standardOutput = FileHandle.nullDevice
        process.standardError = FileHandle.nullDevice
        try process.run()
        guardian = (process, input)
    }

    /// Not by closing its input alone: that is how it learns that the app has ended.
    private func endGuard() {
        guard let guardian else { return }
        if guardian.process.isRunning { kill(guardian.process.processIdentifier, SIGKILL) }
        try? guardian.input.fileHandleForWriting.close()
        self.guardian = nil
    }

    /// The second process. Its input ends with the app, however that ends.
    static func runAsGuard() -> Never {
        // Control-C and `killall` are for both.
        for number in [SIGHUP, SIGINT, SIGTERM] { signal(number, SIG_IGN) }
        _ = try? FileHandle.standardInput.readToEnd()
        alarm(60) // Then it gives up: the app may be back by now, and need the port.
        clearUp()
        exit(0)
    }

    /// Takes away the route that the app has left, if any. It holds the local port meanwhile: the app, started
    /// again, then does not count on that route, and it is too late for most others.
    static func clearUp(
        settingsURL: URL = SettingsStore.defaultURL, localPort: UInt16 = TabletRelay.localPort,
        tailscale: () throws -> String = { try TSAccess.cachedExecutable() }
    ) {
        guard let port = SettingsStore.readDictionary(from: settingsURL)["tabletRelayRoute"] as? Int else { return }
        let hold = socket(AF_INET, SOCK_STREAM, 0)
        defer { Darwin.close(hold) }
        var yes: Int32 = 1 // Or connections that have just ended would be in the way.
        setsockopt(hold, SOL_SOCKET, SO_REUSEADDR, &yes, socklen_t(MemoryLayout<Int32>.size))
        var address = sockaddr_in()
        address.sin_family = sa_family_t(AF_INET)
        address.sin_port = localPort.bigEndian
        address.sin_addr.s_addr = inet_addr("127.0.0.1")
        for _ in 0..<100 { // The system may still be closing the app's.
            let bound = withUnsafePointer(to: &address) {
                $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { Darwin.bind(hold, $0, socklen_t(MemoryLayout<sockaddr_in>.size)) }
            }
            if bound == 0 { break }
            usleep(1_000)
        }
        // The settings go on naming it: the app may have ended while Tailscale's command was still adding it.
        while (try? TSAccess.removeServeRoute(cli: tailscale(), remotePort: port, localPort: localPort)) == nil { sleep(1) }
    }

    // MARK: - The device's certificate

    /// What the user compares with the app on the device before turning the relay on. Sends no request.
    func look(at address: String) async throws -> (fingerprint: String, key: String) {
        let seen = OSAllocatedUnfairLock<(fingerprint: String, key: String)?>(initialState: nil)
        let http = PeerHTTP { certificate in
            if let key = Self.keyPrint(certificate) {
                seen.withLock { $0 = (Self.fingerprint(certificate), key) }
            }
            return false
        }
        defer { http.close() }
        let result = await send("GET", "/", to: address, over: http)
        if let found = seen.withLock({ $0 }) { return found }
        guard case .failure(let error) = result else { throw Trouble.silent }
        throw Trouble(error)
    }

    static func keyPrint(_ certificate: SecCertificate) -> String? {
        guard let key = SecCertificateCopyKey(certificate), let raw = SecKeyCopyExternalRepresentation(key, nil) else { return nil }
        return SHA256.hash(data: raw as Data).map { String(format: "%02x", $0) }.joined()
    }

    /// As the app on the device and browsers show it.
    static func fingerprint(_ certificate: SecCertificate) -> String {
        SHA256.hash(data: SecCertificateCopyData(certificate) as Data).map { String(format: "%02X", $0) }.joined(separator: ":")
    }

    // MARK: - Requests

    private nonisolated func answer(_ request: HTTPRequest) async -> HostResponse {
        let headers = request.headers
        // Serve passes the original authority and adds who asks. Never accept a public Funnel request.
        guard let way = way.withLock({ $0 }),
              headers["tailscale-funnel-request"] == nil,
              let host = headers["host"], "https://" + host == way.origin,
              let viewer = headers["x-forwarded-for"]?.split(separator: ",").last?.trimmingCharacters(in: .whitespaces),
              isProxy(request.clientIP, request.clientPort, localPort) else {
            return .error("Unknown host.", status: 403)
        }
        // Such a path would be another one by the time it gets to the device.
        // Looked at by bytes: with a combining mark after it, a slash is no `Character` of its own.
        let parts = request.path.utf8.split(separator: UInt8(ascii: "/"), omittingEmptySubsequences: false).dropFirst().map { String($0) }
        guard !parts.dropLast().contains(""), !parts.contains("."), !parts.contains("..") else {
            return .error("Not found.", status: 404)
        }
        let reads = request.method == "GET" || request.method == "HEAD"
        guard reads || request.method == "POST" || request.method == "DELETE" else {
            return .error("Method not supported.", status: 405)
        }
        guard request.path.hasPrefix("/api/") else {
            return reads ? await page(request.path, for: way.tablet.name) : .error("Method not supported.", status: 405)
        }
        guard reads || headers["origin"]?.lowercased() == way.origin else {
            return .error("Open this action from CokacRemote.", status: 403)
        }
        let body: Data
        do {
            body = try await request.readBodyData(maxBytes: Self.maxBody)
        } catch HTTPBodyError.payloadTooLarge {
            return .error("Request body too large.", status: 413)
        } catch {
            return .error("Invalid HTTP request body.", status: 400)
        }

        let signsIn = request.path == "/api/auth/password" && request.method == "POST"
        let reply = signsIn ? await signIn(request, with: body, from: viewer, on: way) : await pass(request, body, on: way)
        if signsIn || request.path == "/api/auth/logout" {
            HostHTTPServer.recordSignIn(in: accessLog, path: request.path, reply: reply, peer: viewer, tablet: way.tablet.name)
        }
        return reply
    }

    /// Browsers and password managers may offer the password of the Mac here, as they go by its name. The
    /// device never gets that one, but one that is wrong, so its answer is like that to any other. As the
    /// device sees what arrives, it could still try passwords of the Mac here itself. So every attempt
    /// counts as one at the Mac's own page would, whatever the device says to it.
    private nonisolated func signIn(_ request: HTTPRequest, with password: Data, from viewer: String, on way: Way) async -> HostResponse {
        if let record = SettingsStore.readDictionary(from: settingsURL)["remotePassword"] as? String {
            ownRecord.withLock { known in
                guard known != record else { return }
                own.replace(record)
                known = record
            }
        }
        let verdict = await Task.detached { [own] in
            own.route(peer: viewer, method: "POST", path: "/api/auth/password", session: "", cookie: "", body: password).1
        }.value
        guard let verdict else { return .error("Not available.", status: 503) }
        switch ((try? JSONSerialization.jsonObject(with: verdict.body)) as? [String: Any])?["code"] as? String {
        case "password-invalid", "password-unset": return await pass(request, password, on: way)
        case "password-wait", "password-required": return verdict
        default: return await pass(request, Data(UUID().uuidString.utf8), on: way)
        }
    }

    private nonisolated func pass(_ request: HTTPRequest, _ body: Data, on way: Way) async -> HostResponse {
        let headers = request.headers
        // Only these two mean something to the device. Above all no cookie goes there and none comes
        // back: cookies do not know ports, so they are those of this Mac's host and of whatever else
        // has this name. The device needs none, a sign-in is the session header. Nor is it told the
        // viewer's address: it could not tell that from what a caller makes up.
        let result = await send(
            request.method == "HEAD" ? "GET" : request.method, request.path, to: way.tablet.address, over: way.http,
            ["X-CokacRemote-Session": headers["x-cokacremote-session"], "Content-Type": headers["content-type"]], body: body)
        switch result {
        case .success(let answer): return answer
        case .failure(let error):
            let korean = headers["accept-language"]?.lowercased().hasPrefix("ko") == true
            return .error(Trouble(error).text(way.tablet.name, korean: korean), status: 502)
        }
    }

    /// The web viewer of this Mac, told whose password it asks for.
    private nonisolated func page(_ path: String, for name: String) async -> HostResponse {
        guard let (file, type) = HostHTTPServer.staticResource(for: path),
              var body = try? await HTTPFileIO.run({ [webRoot] in try Data(contentsOf: webRoot.appendingPathComponent(file)) }) else {
            return .error("Not found.", status: 404)
        }
        if file == "index.html" {
            let safe = name.replacingOccurrences(of: "&", with: "&amp;").replacingOccurrences(of: "\"", with: "&quot;")
                .replacingOccurrences(of: "<", with: "&lt;")
            body = Data(String(decoding: body, as: UTF8.self).replacingOccurrences(of: "<html", with: "<html data-device=\"\(safe)\"").utf8)
        }
        return HostResponse(status: 200, type: type, body: body)
    }

    /// The device refuses what is meant for another address, or comes from a page of another one. That
    /// was checked for this Mac's address above, so here both are the device's own.
    private nonisolated func send(
        _ method: String, _ path: String, to address: String, over http: PeerHTTP, _ headers: [String: String?] = [:], body: Data = Data()
    ) async -> Result<HostResponse, Error> {
        var url = URLComponents()
        url.scheme = "https"
        url.host = address
        url.port = tabletPort
        let origin = url.string
        url.path = path
        guard let origin, let target = url.url else { return .failure(URLError(.badURL)) }
        var request = URLRequest(url: target, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: timeout)
        request.httpMethod = method
        if method != "GET" {
            request.setValue(origin, forHTTPHeaderField: "Origin")
            request.httpBody = body
        }
        for (name, value) in headers { request.setValue(value, forHTTPHeaderField: name) }

        var result = await exchange(request, over: http)
        // The device closes a connection that was quiet for a while, maybe just as this went out. A
        // password is not sent once more, as the device may have counted it.
        if case .failure(let error as URLError) = result, error.code == .networkConnectionLost, path != "/api/auth/password" {
            result = await exchange(request, over: http)
        }
        return result
    }

    private nonisolated func exchange(_ request: URLRequest, over http: PeerHTTP) async -> Result<HostResponse, Error> {
        await withCheckedContinuation { continuation in
            http.send(request, deadline: timeout * 3) { body, response, error in
                guard let body, let response = response as? HTTPURLResponse else {
                    return continuation.resume(returning: .failure(error ?? URLError(.badServerResponse)))
                }
                // Always data, whatever the device calls it: a page from there would run under this Mac's name.
                // A 502 is this Mac's own word, and what is neither an answer nor an error leads elsewhere.
                let status = response.statusCode
                let fits = status == 200 || (400...599).contains(status) && status != 502
                continuation.resume(returning: .success(HostResponse(
                    status: fits ? status : 500, type: "application/json", body: body,
                    extraHeaders: response.value(forHTTPHeaderField: "Retry-After").map { ["Retry-After": $0] } ?? [:])))
            }
        }
    }
}
