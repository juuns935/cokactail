import AppKit
import Darwin
import Foundation
import Network
import Security
import XCTest
@testable import CokacRemote

/// The way from `https://<this Mac>:<port>` through this Mac to an Android device.
final class TabletRelayTests: XCTestCase {
    private static let password = "correct horse"
    private var root: URL!
    private var settings: URL { root.appendingPathComponent("settings.json") }
    private var web: URL { root.appendingPathComponent("web") }
    private var log: AccessLog!
    private var tailscale: FakeTailscale!
    private var tablet: FakeTablet!
    private var relay: TabletRelay!
    private var localPort: UInt16 = 0
    private let proxied = Flag(true)

    override func setUp() async throws {
        root = FileManager.default.temporaryDirectory.appendingPathComponent("CokacRemote-relay-\(UUID())")
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        try FileManager.default.createDirectory(at: web, withIntermediateDirectories: true)
        try Data(#"<!doctype html><html lang="en"><title>mac</title>"#.utf8).write(to: web.appendingPathComponent("index.html"))
        try Data("// mac".utf8).write(to: web.appendingPathComponent("app.js"))
        log = AccessLog(url: root.appendingPathComponent("access.log"))
        tailscale = try FakeTailscale(in: root)
        tablet = try await FakeTablet(FakeIdentity())
        // Below those that macOS gives to outgoing connections.
        localPort = try XCTUnwrap((UInt16(20_000)...30_000).shuffled().prefix(50).first { (try? TCPClient(port: $0)) == nil })
        relay = makeRelay()
    }

    override func tearDown() async throws {
        // Whatever a test did, these two belong to others.
        XCTAssertEqual(tailscale.routes["443"], "http://127.0.0.1:8765")
        XCTAssertEqual(tailscale.routes["7443"], "http://127.0.0.1:17581")
        await relay.stop()
        tablet.stop()
        try? FileManager.default.removeItem(at: root)
    }

    private func makeRelay(timeout: TimeInterval = 5, guardCommand: [String]? = nil) -> TabletRelay {
        TabletRelay(
            webRoot: web, settingsURL: settings, localPort: localPort, tabletPort: Int(tablet.port), timeout: timeout, accessLog: log,
            tailscale: { [path = tailscale.path] in path }, isProxy: { [proxied] _, _, _ in proxied.value },
            guardCommand: guardCommand ?? ["/bin/sh", "-c", #"echo $$ >> "$0"; cat > /dev/null; echo end >> "$0""#, guards.path])
    }

    /// The process number of every guard that a relay has started, and "end" when one has seen the end of its input.
    private var guards: URL { root.appendingPathComponent("guards.log") }
    private var guardLog: [String] {
        ((try? String(contentsOf: guards, encoding: .utf8)) ?? "").split(separator: "\n").map(String.init)
    }

    private func wait(until isTrue: () -> Bool) async throws {
        for _ in 0..<100 where !isTrue() { try await Task.sleep(for: .milliseconds(50)) }
    }

    private func choice(port: Int = 7444) throws -> TabletRelay.Tablet {
        TabletRelay.Tablet(name: "my-tablet", address: "127.0.0.1", key: try XCTUnwrap(tablet.identity.keyPrint), port: port)
    }

    /// Turns the relay on and returns the port that it listens on.
    private func turnOn(port: Int = 7444) async throws -> UInt16 {
        try await relay.turnOn(try choice(port: port), macHost: "mac.ts.net")
        let listening = await relay.listeningPort
        return try XCTUnwrap(listening)
    }

    /// A viewer's request, as Tailscale Serve passes it on.
    private func ask(
        _ method: String = "GET", _ target: String = "/api/status", on port: UInt16, _ headers: [String: String?] = [:], body: String = ""
    ) throws -> WireResponse {
        var all: [String: String?] = [
            "Host": "mac.ts.net:7444", "X-Forwarded-For": "100.64.0.9", "X-Forwarded-Host": "mac.ts.net:7444",
            "X-Forwarded-Proto": "https", "Connection": "close",
        ]
        if method != "GET" && method != "HEAD" { all["Origin"] = "https://mac.ts.net:7444" }
        all.merge(headers) { $1 }
        let client = try TCPClient(port: port)
        let lines = ["\(method) \(target) HTTP/1.1", "Content-Length: \(body.utf8.count)"]
            + all.compactMap { name, value in value.map { "\(name): \($0)" } }
        try client.write(lines.joined(separator: "\r\n") + "\r\n\r\n" + body)
        return try client.response(head: method == "HEAD")
    }

    private func text(_ reply: WireResponse) -> String { String(decoding: reply.body, as: UTF8.self) }

    // MARK: - Off until it is turned on

    func testItIsOffUntilItIsTurnedOn() async throws {
        try await relay.sync(macHost: "mac.ts.net")
        let port = await relay.listeningPort
        XCTAssertNil(port)
        XCTAssertNil(tailscale.routes["7444"])
        XCTAssertEqual(tailscale.changes, [])
        XCTAssertFalse(FileManager.default.fileExists(atPath: settings.path))
    }

    func testItComesBackWithTheAppAndGoesWhenItIsTurnedOff() async throws {
        _ = try await turnOn()
        await relay.quit()
        await relay.stop()
        relay = makeRelay()
        try await relay.sync(macHost: "mac.ts.net")
        let listening = await relay.listeningPort
        let port = try XCTUnwrap(listening)
        XCTAssertEqual(try ask(on: port).status, 200)

        try await relay.turnOff()
        XCTAssertThrowsError(try TCPClient(port: port), "nothing may listen there")
        relay = makeRelay()
        try await relay.sync(macHost: "mac.ts.net")
        let after = await relay.listeningPort
        XCTAssertNil(after)
    }

    func testItCanBeTurnedOnAgainAtOnce() async throws {
        for _ in 0..<3 {
            let port = try await turnOn()
            for _ in 0..<5 { XCTAssertEqual(try ask(on: port).status, 200) } // Leaves connections that just ended.
            try await relay.turnOff()
        }
    }

    func testAServerThatWasStoppedBeforeItRanDoesNotListen() async throws {
        let server = TailHTTPServer(host: "127.0.0.1", port: localPort)
        await server.stop()
        let task = Task { try? await server.run { _ in HostResponse(status: 204, headers: [:]) } }
        try await Task.sleep(for: .milliseconds(300))
        XCTAssertThrowsError(try TCPClient(port: localPort))
        await server.stop()
        await task.value
    }

    func testItListensOnThisMacOnly() async throws {
        let port = try await turnOn()
        for address in DirectNetwork.interfaces().map(\.address) where !address.hasPrefix("127.") {
            XCTAssertThrowsError(try TCPClient(host: address, port: port), address)
        }
    }

    // MARK: - Tailscale Serve

    func testItAddsItsRouteBesideTheOthersAndTakesOnlyThatAway() async throws {
        let port = try await turnOn()
        XCTAssertEqual(tailscale.routes["7444"], "http://127.0.0.1:\(port)")
        try await relay.sync(macHost: "mac.ts.net") // Again and again while the app runs.
        XCTAssertEqual(tailscale.changes, ["serve --bg --https=7444 http://127.0.0.1:\(port)"])

        try await relay.turnOff()
        XCTAssertNil(tailscale.routes["7444"])
        XCTAssertEqual(tailscale.changes.last, "serve --https=7444 off")
        XCTAssertEqual(tailscale.changes.count, 2)
    }

    func testAPortThatIsServedAlreadyIsLeftAlone() async throws {
        tailscale.routes["7444"] = "http://127.0.0.1:3000"
        let error = await failure { _ = try await self.turnOn() }
        XCTAssertTrue(error?.contains("7444") == true, error ?? "no error")
        XCTAssertEqual(tailscale.changes, [])
        XCTAssertEqual(tailscale.routes["7444"], "http://127.0.0.1:3000")
        // It did not come on, so there is nothing to come back later either.
        let listening = await relay.listeningPort
        XCTAssertNil(listening)
        let saved = await relay.tablet
        XCTAssertNil(saved)
    }

    func testAPortThatAnotherProgramOfThisMacListensOnIsLeftAlone() async throws {
        let other = TailHTTPServer(host: "127.0.0.1", port: 0)
        let task = Task { try? await other.run { _ in HostResponse(status: 204, headers: [:]) } }
        try await other.waitUntilListening()
        let listening = await other.listeningPort
        let taken = Int(try XCTUnwrap(listening))
        let error = await failure { _ = try await self.turnOn(port: taken) }
        XCTAssertTrue(error?.contains("\(taken)") == true, error ?? "no error")
        XCTAssertEqual(tailscale.changes, [])
        await other.stop()
        task.cancel()

        // One that listens for IPv6 only, one that does for all of IPv4, and one on a Tailscale address of this Mac.
        let own = DirectNetwork.interfaces().first { $0.address != "127.0.0.1" }?.address
        tailscale.addresses = own.map { [$0] } ?? []
        for (family, address) in [(AF_INET6, nil), (AF_INET, nil), (AF_INET, own)] {
            let (fd, port) = try listen(family, at: address)
            defer { Darwin.close(fd) }
            let error = await failure { _ = try await self.turnOn(port: port) }
            XCTAssertNotNil(error, "\(family) \(address ?? "any")")
            XCTAssertEqual(tailscale.changes, [])
        }
    }

    /// Tailscale's own have, whenever the route was there a moment ago.
    func testConnectionsThatHaveJustEndedDoNotStandInTheWay() async throws {
        let (fd, port) = try listen(AF_INET)
        let client = try TCPClient(port: UInt16(port))
        let accepted = Darwin.accept(fd, nil, nil)
        XCTAssertGreaterThanOrEqual(accepted, 0)
        Darwin.close(accepted)
        Darwin.close(fd)
        XCTAssertThrowsError(try client.response())
        withExtendedLifetime(client) {}
        _ = try await turnOn(port: port)
        XCTAssertNotNil(tailscale.routes["\(port)"])
    }

    /// On every address of that family, or on one for IPv4.
    private func listen(_ family: Int32, at one: String? = nil) throws -> (fd: Int32, port: Int) {
        let fd = socket(family, SOCK_STREAM, 0)
        var only: Int32 = 1
        if family == AF_INET6 { setsockopt(fd, IPPROTO_IPV6, IPV6_V6ONLY, &only, socklen_t(MemoryLayout.size(ofValue: only))) }
        var address = sockaddr_in6() // For IPv4, `sin6_flowinfo` is where the address is.
        address.sin6_family = sa_family_t(family)
        if let one { address.sin6_flowinfo = inet_addr(one) }
        var size = socklen_t(family == AF_INET6 ? MemoryLayout<sockaddr_in6>.size : MemoryLayout<sockaddr_in>.size)
        let done = withUnsafeMutablePointer(to: &address) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { Darwin.bind(fd, $0, size) == 0 && Darwin.listen(fd, 1) == 0 && getsockname(fd, $0, &size) == 0 }
        }
        XCTAssertTrue(done)
        return (fd, Int(address.sin6_port.byteSwapped))
    }

    func testAMacThatGotAnotherNameKeepsItsRoute() async throws {
        // Not 7444, which Tailscale listens on where this very thing is turned on.
        let route = localPort + 1
        let port = try await turnOn(port: Int(route))
        // Tailscale itself listens on the port meanwhile, as it does on a Mac.
        let served = TailHTTPServer(host: "127.0.0.1", port: route)
        let task = Task { try? await served.run { _ in HostResponse(status: 204, headers: [:]) } }
        try await served.waitUntilListening()
        tailscale.name = "new-mac.ts.net"
        try await relay.sync(macHost: "new-mac.ts.net")
        XCTAssertEqual(try ask(on: port, ["Host": "new-mac.ts.net:\(route)"]).status, 200)
        XCTAssertEqual(try ask(on: port, ["Host": "mac.ts.net:\(route)"]).status, 403)
        try await relay.turnOff()
        XCTAssertNil(tailscale.routes["\(route)"])
        await served.stop()
        task.cancel()
    }

    func testARouteUnderAnEarlierNameDoesNotStandInTheWay() async throws {
        _ = try await turnOn()
        tailscale.name = "new-mac.ts.net"
        // Tailscale's command only knows the name of now. Nobody can reach the other any more.
        try await relay.turnOff()
        XCTAssertEqual(tailscale.changes.count, 1)
        _ = try await turnOn(port: 7555)
        XCTAssertNotNil(tailscale.routes["7555"])
    }

    func testThePortsOfOthersCannotBeChosen() async throws {
        for port in [443, 7443, 0, 80, 65536, -1] {
            let error = await failure { _ = try await self.turnOn(port: port) }
            XCTAssertNotNil(error, "\(port)")
        }
        XCTAssertEqual(tailscale.changes, [])
    }

    func testARouteThatSomeoneElseMadeStays() async throws {
        // Put there by hand, before the relay came on.
        tailscale.routes["7444"] = "http://127.0.0.1:\(localPort)"
        _ = try await turnOn()
        try await relay.turnOff()
        XCTAssertEqual(tailscale.changes, [])

        // Put there by hand in place of the relay's own.
        tailscale.routes["7444"] = nil
        _ = try await turnOn()
        tailscale.routes["7444"] = "http://127.0.0.1:3000"
        try await relay.turnOff()
        XCTAssertEqual(tailscale.routes["7444"], "http://127.0.0.1:3000")
        XCTAssertEqual(tailscale.changes.count, 1)
    }

    func testARouteThatCouldNotBeTakenAwayGoesLater() async throws {
        let port = try await turnOn()
        tailscale.broken = true
        let error = await failure { try await self.relay.turnOff() }
        XCTAssertNotNil(error)
        // Nobody gets through even so, and no other program gets the port that the route leads to.
        XCTAssertEqual(try ask(on: port).status, 403)
        tailscale.broken = false
        try await relay.sync(macHost: "mac.ts.net")
        XCTAssertNil(tailscale.routes["7444"])
        XCTAssertThrowsError(try TCPClient(port: port))
    }

    func testARouteThatCouldNotBeTakenAwayGoesAfterTheNextStart() async throws {
        _ = try await turnOn()
        tailscale.broken = true
        let error = await failure { try await self.relay.turnOff() }
        XCTAssertNotNil(error)
        await relay.quit()
        await relay.stop()
        XCTAssertNotNil(tailscale.routes["7444"])
        tailscale.broken = false
        relay = makeRelay()
        try await relay.sync(macHost: "mac.ts.net")
        XCTAssertNil(tailscale.routes["7444"])
    }

    /// Tailscale would hand passwords to whatever has the local port.
    func testTheRouteGoesWhenAnotherProgramHasTheLocalPort() async throws {
        _ = try await turnOn()
        await relay.stop() // The app has crashed, and its guard with it.
        XCTAssertNotNil(tailscale.routes["7444"])
        let other = TailHTTPServer(host: "127.0.0.1", port: localPort)
        let task = Task { try? await other.run { _ in HostResponse(status: 204, headers: [:]) } }
        try await other.waitUntilListening()

        relay = makeRelay()
        let error = await failure { try await self.relay.sync(macHost: "mac.ts.net") }
        XCTAssertNotNil(error)
        XCTAssertNil(tailscale.routes["7444"])

        await other.stop()
        await task.value
        try await relay.sync(macHost: "mac.ts.net")
        XCTAssertNotNil(tailscale.routes["7444"])
        let port = await relay.listeningPort
        XCTAssertEqual(try ask(on: try XCTUnwrap(port)).status, 200)
    }

    func testTheRouteGoesWhenTheRelayStopsListening() async throws {
        _ = try await turnOn()
        await relay.server?.stop() // As if the system had ended it.
        for _ in 0..<100 where tailscale.routes["7444"] != nil { try await Task.sleep(for: .milliseconds(50)) }
        XCTAssertNil(tailscale.routes["7444"])
        try await relay.sync(macHost: "mac.ts.net")
        XCTAssertNotNil(tailscale.routes["7444"])
        XCTAssertEqual(try ask(on: localPort).status, 200)
    }

    /// Tailscale keeps the route when the app ends.
    func testTheRouteGoesBeforeTheAppLetsTheLocalPortGo() async throws {
        let port = try await turnOn()
        await relay.quit()
        XCTAssertNil(tailscale.routes["7444"])
        XCTAssertNoThrow(try TCPClient(port: port))
        // Whatever the app was still about to do does not bring it back.
        try await relay.sync(macHost: "mac.ts.net")
        XCTAssertNil(tailscale.routes["7444"])
    }

    func testAGuardRunsForAsLongAsTheRelayIsOn() async throws {
        _ = try await turnOn()
        try await relay.sync(macHost: "mac.ts.net")
        try await wait { !self.guardLog.isEmpty }
        XCTAssertEqual(guardLog.count, 1)

        let first = try XCTUnwrap(guardLog.first.flatMap(pid_t.init))
        kill(first, SIGKILL)
        try await wait { kill(first, 0) != 0 }
        try await relay.sync(macHost: "mac.ts.net")
        try await wait { self.guardLog.count > 1 }
        XCTAssertEqual(guardLog.count, 2)

        // Turned off, it goes without having been told that the app has ended: the relay may be on again by then.
        let second = try XCTUnwrap(guardLog.last.flatMap(pid_t.init))
        try await relay.turnOff()
        try await wait { kill(second, 0) != 0 }
        XCTAssertNotEqual(kill(second, 0), 0)
        XCTAssertFalse(guardLog.contains("end"))
    }

    /// The route of an earlier run may lead to that port already.
    func testTheGuardIsThereBeforeTheRelayListens() async throws {
        _ = try await turnOn()
        await relay.stop() // The app has crashed, and its guard with it.
        try await wait { !self.guardLog.isEmpty }
        let other = TailHTTPServer(host: "127.0.0.1", port: localPort)
        let task = Task { try? await other.run { _ in HostResponse(status: 204, headers: [:]) } }
        try await other.waitUntilListening()
        tailscale.broken = true
        relay = makeRelay()
        let error = await failure { try await self.relay.sync(macHost: "mac.ts.net") }
        XCTAssertNotNil(error)
        try await wait { self.guardLog.count > 1 }
        XCTAssertEqual(guardLog.count, 2)
        await other.stop()
        await task.value
    }

    func testThereIsNoRouteWithoutAGuard() async throws {
        relay = makeRelay(guardCommand: [root.appendingPathComponent("nothing").path])
        let error = await failure { _ = try await self.turnOn() }
        XCTAssertNotNil(error)
        XCTAssertEqual(tailscale.changes, [])
    }

    func testTheGuardClearsUpAfterACrash() async throws {
        _ = try await turnOn()
        XCTAssertEqual(try ask(on: localPort).status, 200) // Leaves a connection that just ended.
        await relay.stop() // The app has crashed.
        XCTAssertNotNil(tailscale.routes["7444"])
        tailscale.broken = true
        let done = Flag(false)
        Thread.detachNewThread { [settings, localPort, path = tailscale.path] in
            TabletRelay.clearUp(settingsURL: settings, localPort: localPort) { path }
            done.value = true
        }
        try await Task.sleep(for: .milliseconds(500))
        XCTAssertFalse(done.value)
        // Nobody else gets the port while the route leads to it.
        let other = TailHTTPServer(host: "127.0.0.1", port: localPort)
        let task = Task { try? await other.run { _ in HostResponse(status: 204, headers: [:]) } }
        let error = await failure { try await other.waitUntilListening() }
        XCTAssertNotNil(error)
        await other.stop()
        await task.value

        tailscale.broken = false
        try await wait { done.value }
        XCTAssertTrue(done.value)
        XCTAssertNil(tailscale.routes["7444"])
        relay = makeRelay()
        try await relay.sync(macHost: "mac.ts.net")
        XCTAssertNotNil(tailscale.routes["7444"])
        XCTAssertEqual(try ask(on: localPort).status, 200)
    }

    func testTheGuardLeavesTheRoutesOfOthers() async throws {
        _ = try await turnOn()
        await relay.stop()
        tailscale.routes["7444"] = "http://127.0.0.1:3000"
        TabletRelay.clearUp(settingsURL: settings, localPort: localPort) { [path = tailscale.path] in path }
        XCTAssertEqual(tailscale.routes["7444"], "http://127.0.0.1:3000")
        XCTAssertEqual(tailscale.changes.count, 1)
    }

    func testTheGuardHasNothingToDoAfterACleanEnd() async throws {
        _ = try await turnOn()
        await relay.quit()
        await relay.stop()
        // It looks like the relay's, but somebody else has made it.
        tailscale.routes["7444"] = "http://127.0.0.1:\(localPort)"
        TabletRelay.clearUp(settingsURL: settings, localPort: localPort) { [path = tailscale.path] in path }
        XCTAssertNotNil(tailscale.routes["7444"])
    }

    /// Tailscale's command may still be adding the route when the app that called it is gone.
    func testARouteThatComesAfterTheGuardHasLookedGoesWithTheNextEnd() async throws {
        _ = try await turnOn()
        await relay.stop()
        tailscale.routes["7444"] = nil
        TabletRelay.clearUp(settingsURL: settings, localPort: localPort) { [path = tailscale.path] in path }
        tailscale.routes["7444"] = "http://127.0.0.1:\(localPort)"
        relay = makeRelay()
        try await relay.sync(macHost: "mac.ts.net")
        await relay.quit()
        XCTAssertNil(tailscale.routes["7444"])
    }

    /// The program itself. With no route in its settings it has no reason to ask Tailscale for anything.
    func testTheAppIsItsOwnGuard() async throws {
        let app = Bundle(for: Self.self).bundleURL.deletingLastPathComponent().appendingPathComponent("CokacRemote")
        guard FileManager.default.isExecutableFile(atPath: app.path) else { throw XCTSkip("The app was not built") }
        let process = Process(), input = Pipe()
        process.executableURL = app
        process.arguments = [TabletRelay.guardArgument]
        process.environment = ProcessInfo.processInfo.environment.merging(["COKACREMOTE_SETTINGS_PATH": settings.path]) { $1 }
        process.standardInput = input
        try process.run()
        try await wait { ignores(SIGTERM, process.processIdentifier) }
        process.terminate() // `killall` is for the app and its guard alike.
        try await Task.sleep(for: .milliseconds(300))
        XCTAssertTrue(process.isRunning)
        try input.fileHandleForWriting.close()
        try await wait { !process.isRunning }
        guard !process.isRunning else { return XCTFail("It goes on without the app") }
        XCTAssertEqual(process.terminationStatus, 0)
    }

    private func ignores(_ number: Int32, _ process: pid_t) -> Bool {
        var info = kinfo_proc(), size = MemoryLayout<kinfo_proc>.stride
        var name = [CTL_KERN, KERN_PROC, KERN_PROC_PID, process]
        return sysctl(&name, 4, &info, &size, nil, 0) == 0 && info.kp_proc.p_sigignore & (1 << (number - 1)) != 0
    }

    func testARouteThatWasMadePublicGoesToo() async throws {
        _ = try await turnOn()
        tailscale.funnel = true
        try await relay.turnOff()
        XCTAssertNil(tailscale.routes["7444"])
    }

    func testARouteIsNotForgottenWhileThisMacIsSignedOut() async throws {
        _ = try await turnOn()
        tailscale.name = ""
        let error = await failure { try await self.relay.turnOff() }
        XCTAssertNotNil(error)
        tailscale.name = "mac.ts.net"
        try await relay.sync(macHost: "mac.ts.net")
        XCTAssertNil(tailscale.routes["7444"])
    }

    func testAnotherPortTakesThePlaceOfTheFirst() async throws {
        _ = try await turnOn()
        let port = try await turnOn(port: 7555)
        XCTAssertNil(tailscale.routes["7444"])
        XCTAssertEqual(tailscale.routes["7555"], "http://127.0.0.1:\(port)")
        XCTAssertEqual(try ask(on: port, ["Host": "mac.ts.net:7555"]).status, 200)
        XCTAssertEqual(try ask(on: port).status, 403)
    }

    // MARK: - Who gets through, and where to

    func testOnlyWhatTailscaleServeBringsGetsThrough() async throws {
        let port = try await turnOn()
        XCTAssertEqual(try ask(on: port).status, 200)
        XCTAssertEqual(tablet.requests.count, 1)

        for headers: [String: String?] in [
            ["X-Forwarded-For": nil],
            ["Tailscale-Funnel-Request": "?1"],
            ["Host": nil], ["Host": "evil.example"], ["Host": "mac.ts.net"], ["Host": "mac.ts.net:7443"], ["Host": "127.0.0.1:\(port)"],
        ] {
            XCTAssertEqual(try ask(on: port, headers).status, 403, "\(headers)")
        }
        proxied.value = false // Another program on this Mac that says the same.
        XCTAssertEqual(try ask(on: port).status, 403)
        XCTAssertEqual(tablet.requests.count, 1)
    }

    func testAPageOfAnotherAddressCannotAct() async throws {
        let port = try await turnOn()
        // The host of this Mac is another address too, although it has the same name.
        for origin in [nil, "null", "https://evil.example", "https://mac.ts.net", "https://mac.ts.net:7443"] {
            XCTAssertEqual(try ask("POST", "/api/offer", on: port, ["Origin": origin], body: "{}").status, 403, origin ?? "none")
        }
        XCTAssertEqual(tablet.requests.count, 0)
        XCTAssertEqual(try ask("POST", "/api/offer", on: port, body: "{}").status, 200)
    }

    func testARequestCannotChooseWhereItGoes() async throws {
        let port = try await turnOn()
        let elsewhere = try await FakeTablet(FakeIdentity())
        defer { elsewhere.stop() }
        let other = "127.0.0.1:\(elsewhere.port)"
        for target in ["//\(other)/", "/@\(other)/", "/\\\(other)/", "/https://\(other)/", "/?url=https://\(other)/", "/%2F%2F\(other)/", "/../../x"] {
            for start in ["", "/api"] {
                _ = try ask("GET", start + target, on: port, ["X-Forwarded-Host": other, "Forwarded": "host=\(other)", "X-Original-URL": "https://\(other)/"])
            }
        }
        XCTAssertEqual(try ask("GET", "https://\(other)/", on: port).status, 400)
        XCTAssertEqual(elsewhere.connections, 0)
        for request in tablet.requests {
            XCTAssertFalse(request.line.contains("/../") || request.line.hasPrefix("GET /x "), request.line)
            XCTAssertEqual(request.headers["host"], "127.0.0.1:\(tablet.port)")
            XCTAssertNil(request.headers["x-original-url"])
        }
        XCTAssertFalse(tablet.requests.isEmpty)
    }

    func testTheDeviceSeesItsOwnAddress() async throws {
        let port = try await turnOn()
        let reply = try ask("POST", "/api/sessions/a%20b/stream", on: port, ["X-CokacRemote-Session": "abc", "Content-Type": "application/json"], body: #"{"fps":60}"#)
        XCTAssertEqual(reply.status, 200)
        let seen = try XCTUnwrap(tablet.requests.first)
        XCTAssertEqual(seen.line, "POST /api/sessions/a%20b/stream HTTP/1.1")
        XCTAssertEqual(seen.headers["origin"], "https://127.0.0.1:\(tablet.port)")
        XCTAssertEqual(seen.headers["x-cokacremote-session"], "abc")
        XCTAssertEqual(seen.headers["content-type"], "application/json")
        XCTAssertEqual(seen.body, #"{"fps":60}"#)
    }

    func testASignInCannotGoByAnotherPath() async throws {
        let port = try await turnOn()
        // Tidied up on the way, it would be one that the log of this Mac does not know of.
        for path in ["/x/../api/auth/password", "/./api/auth/password", "/x/%2e%2e/api/auth/password", "/api/auth/password/.", "//api/auth/password"] {
            XCTAssertEqual(try ask("POST", path, on: port, body: Self.password).status, 404, path)
        }
        XCTAssertFalse(tablet.requests.contains { $0.line.hasPrefix("POST /api/auth/password ") })
    }

    func testOnlyTheApiReachesTheDevice() async throws {
        let port = try await turnOn()
        for target in [
            "/", "/x", "/api", "/API/status", "/apix/status", "/x/api/status", "/%2Fapi/status", "/;/api/status", "/.%2Fapi/status",
            "/api%2Fstatus", "/api/..%2Fx", "/api/..%2F%CC%81x", "/api/x/%2F%CC%81y", "/api/%2e%2e/x", "/api/status?next=/../x", "/api/status%3Fa=b", "/api/%5C..%5Cx", "/api/a%0D%0Ab",
        ] {
            _ = try ask("GET", target, on: port, ["Cookie": "sid=mac"])
        }
        XCTAssertFalse(tablet.requests.isEmpty)
        for request in tablet.requests {
            let path = request.line.split(separator: " ")[1]
            XCTAssertTrue(path.hasPrefix("/api/") && !path.contains("/..") && !path.contains("?") && !path.contains("//"), request.line)
            XCTAssertNil(request.headers["cookie"])
            XCTAssertEqual(Set(request.headers.keys).subtracting(["host", "connection", "content-length"]), [], request.line)
        }
    }

    /// These would hold for everything under the name of this Mac, or lead elsewhere.
    func testNoHeaderOfTheDeviceGetsOut() async throws {
        let port = try await turnOn()
        tablet.adds = [
            "Set-Cookie: sid=x; Domain=ts.net; Path=/", "Clear-Site-Data: \"*\"", "Strict-Transport-Security: max-age=0", "Service-Worker-Allowed: /",
            "Location: https://evil.example/", "Refresh: 0; url=https://evil.example/", "Link: </x.js>; rel=preload", "Alt-Svc: h2=\"evil.example:443\"",
            "Access-Control-Allow-Origin: *", "Access-Control-Allow-Credentials: true", "Content-Security-Policy: sandbox", "Cache-Control: public, max-age=9999",
            "Retry-After: 3",
        ]
        let reply = try ask(on: port)
        XCTAssertEqual(reply.status, 200)
        XCTAssertEqual(reply.headers["retry-after"], "3")
        XCTAssertEqual(reply.headers["cache-control"], "no-store")
        XCTAssertEqual(
            Set(reply.headers.keys).subtracting(["connection", "content-length"]),
            ["content-type", "cache-control", "x-frame-options", "x-content-type-options", "retry-after"])
        // Nor inside of the one that may.
        tablet.adds = ["Retry-After: 3\nSet-Cookie: sid=x"]
        XCTAssertFalse(String(describing: try ask(on: port).headers).contains("sid=x"))
    }

    /// The page shows the reason of a 502 as this Mac's own words. The others would lead a browser on or upset Serve.
    func testTheDeviceCannotAnswerInTheNameOfThisMac() async throws {
        let port = try await turnOn()
        for (status, expected) in [(502, 500), (204, 500), (304, 500), (301, 500), (307, 500), (503, 503), (409, 409), (401, 401)] {
            tablet.status = status
            XCTAssertEqual(try ask(on: port).status, expected, "\(status)")
        }
    }

    func testAnAnswerWithoutAnEndIsCutOff() async throws {
        await relay.stop()
        relay = makeRelay(timeout: 1)
        let port = try await turnOn()
        tablet.body = Data(repeating: 0x20, count: 512 * 1024 + 1)
        XCTAssertEqual(try ask(on: port).status, 502)
        tablet.body = nil
        // More than may come, more than ever comes, and none said.
        for line in ["Content-Length: 999999", "Content-Length: 99999", "Content-Length: -1", "Transfer-Encoding: chunked, not Content-Length"] {
            tablet.adds = [line]
            XCTAssertEqual(try ask(on: port).status, 502, line)
        }
        tablet.adds = ["X: " + String(repeating: "x", count: 100_000)]
        XCTAssertEqual(try ask(on: port).status, 502)
    }

    func testAnAnswerThatGoesOnComingIsCutOff() async throws {
        await relay.stop()
        relay = makeRelay(timeout: 1)
        let port = try await turnOn()
        tablet.drips = true
        let start = Date()
        XCTAssertEqual(try ask(on: port).status, 502)
        let took = Date().timeIntervalSince(start)
        XCTAssertTrue((2.5...5).contains(took), "something came all the time, but three times the timeout is the most: \(took)")
    }

    /// Cookies and saved passwords go by the name of this Mac, so the device gets no say in what runs there.
    func testThePageComesFromThisMacAndTheDeviceOnlyAnswersIt() async throws {
        let port = try await turnOn()
        let page = try ask("GET", "/", on: port)
        XCTAssertEqual(page.status, 200)
        XCTAssertEqual(page.headers["content-type"], "text/html; charset=utf-8")
        XCTAssertEqual(text(page), #"<!doctype html><html data-device="my-tablet" lang="en"><title>mac</title>"#)
        XCTAssertEqual(text(try ask("GET", "/display/1", on: port)), text(page))
        XCTAssertEqual(text(try ask("GET", "/app.js", on: port)), "// mac")
        XCTAssertEqual(try ask("HEAD", "/app.js", on: port).headers["content-length"], "6")
        // With a combining mark, a slash is no character of its own.
        try Data("// outside".utf8).write(to: root.appendingPathComponent("\u{301}x.js"))
        for path in ["/none.js", "/settings.json", "/../settings.json", "/..%2F%CC%81x.js", "/web/app.js", "/api"] {
            XCTAssertEqual(try ask("GET", path, on: port).status, 404, path)
        }
        XCTAssertNil(HostHTTPServer.staticResource(for: "/../\u{301}x.js"), "the host of this Mac asks nobody else")
        XCTAssertEqual(try ask("POST", "/", on: port).status, 405)
        XCTAssertEqual(tablet.requests.count, 0)

        // Whatever the device calls its answer, a browser that opens it gets data and no page.
        let answer = try ask("GET", "/api/status", on: port)
        XCTAssertEqual(text(answer), FakeTablet.page)
        XCTAssertEqual(answer.headers["content-type"], "application/json")
        XCTAssertEqual(answer.headers["x-content-type-options"], "nosniff")
    }

    func testAnEndlessBodyIsRefused() async throws {
        let port = try await turnOn()
        XCTAssertEqual(try ask("POST", "/api/offer", on: port, body: String(repeating: "x", count: 512 * 1024 + 1)).status, 413)
        XCTAssertEqual(tablet.requests.count, 0)
    }

    /// So none goes out on one that the device is about to close, and none has to be sent twice.
    func testEveryRequestHasAConnectionOfItsOwn() async throws {
        let port = try await turnOn()
        for count in 1...3 {
            XCTAssertEqual(try ask(on: port).status, 200)
            XCTAssertEqual(tablet.connections, count)
        }
        XCTAssertEqual(tablet.requests.last?.headers["connection"], "close")
        // The device may have counted a password that it did not answer.
        tablet.dropsNext = true
        XCTAssertEqual(try ask("POST", "/api/auth/password", on: port, body: "wrong password").status, 502)
        log.flush(writingRepeats: true)
        XCTAssertTrue(log.tail(5).contains { $0.contains("login-error") && $0.contains("status=502") }, "\(log.tail(5))")
        XCTAssertEqual(tablet.connections, 4)
        XCTAssertFalse(tablet.requests.contains { $0.line.contains("password") })
    }

    /// The device has room for 64 connections, for its own viewers too.
    func testViewersCannotTakeAllConnectionsOfTheDevice() async throws {
        await relay.stop()
        relay = makeRelay(timeout: 2)
        let port = try await turnOn()
        tablet.silent = true
        let clients = try requests(40, on: port)
        try await wait { tablet.connections >= 16 }
        XCTAssertEqual(try ask(on: port).status, 503)
        XCTAssertEqual(tablet.connections, 16)
        clients.forEach { $0.close() }
        tablet.silent = false
        try await wait { (try? ask(on: port).status) == 200 } // When those have ended.
        XCTAssertEqual(try ask(on: port).status, 200)
    }

    /// The user may take another because the first does not answer.
    func testAnotherDeviceDoesNotWaitForWhatTheFirstLeftOpen() async throws {
        await relay.stop()
        relay = makeRelay(timeout: 30)
        let port = try await turnOn()
        tablet.silent = true
        let clients = try requests(16, on: port)
        try await wait { tablet.requests.count == 16 }
        tablet.silent = false
        var other = try choice()
        other.name = "other-tablet"
        try await relay.turnOn(other, macHost: "mac.ts.net")
        XCTAssertEqual(try ask(on: port).status, 200)
        for client in clients { XCTAssertEqual(try client.response().status, 502) }
    }

    private func requests(_ count: Int, on port: UInt16) throws -> [TCPClient] {
        try (0..<count).map { _ in
            let client = try TCPClient(port: port)
            try client.write("GET /api/status HTTP/1.1\r\nHost: mac.ts.net:7444\r\nX-Forwarded-For: 100.64.0.9\r\n\r\n")
            return client
        }
    }

    func testTurningItOffEndsWhatIsOpen() async throws {
        await relay.stop()
        relay = makeRelay(timeout: 30)
        let port = try await turnOn()
        tablet.silent = true
        let clients = try requests(1, on: port)
        try await wait { !tablet.requests.isEmpty }
        let start = Date()
        try await relay.turnOff()
        XCTAssertLessThan(Date().timeIntervalSince(start), 5)
        clients.forEach { $0.close() }
    }

    /// A viewer may still be sending when the user takes another device, or the password may be being looked at.
    func testNothingGoesToADeviceThatIsNoLongerTheOne() async throws {
        let port = try await turnOn()
        let client = try TCPClient(port: port)
        try client.write("POST /api/auth/password HTTP/1.1\r\nHost: mac.ts.net:7444\r\nOrigin: https://mac.ts.net:7444\r\nX-Forwarded-For: 100.64.0.9\r\nContent-Length: \(Self.password.utf8.count)\r\n\r\n")
        try await Task.sleep(for: .milliseconds(300))
        var other = try choice()
        other.key = try XCTUnwrap(FakeIdentity().keyPrint)
        try await relay.turnOn(other, macHost: "mac.ts.net")
        try client.write(Self.password)
        XCTAssertEqual(try client.response().status, 502)
        XCTAssertEqual(tablet.connections, 0)
    }

    func testARequestCannotHoldAnother() async throws {
        for (path, value) in [("/api/a", "x\r\nHost: y"), ("/api/a", "x\n"), ("/api/a HTTP/1.1\r\nHost: y", "x"), ("/api/a b", "x")] {
            do {
                _ = try await PinnedHTTP(host: "127.0.0.1", port: Int(tablet.port), timeout: 2) { _ in true }.send("GET", path, ["Content-Type": value])
                XCTFail("sent \(path) \(value)")
            } catch {}
        }
        XCTAssertEqual(tablet.connections, 0)

        // What comes with a request that has no body would be the next request.
        let port = try await turnOn()
        XCTAssertEqual(try ask("GET", "/api/a", on: port, body: "POST /api/b HTTP/1.1\r\n\r\n").status, 200)
        XCTAssertEqual(tablet.requests.map(\.line), ["GET /api/a HTTP/1.1"])
        XCTAssertEqual(tablet.requests.first?.headers["content-length"], "0")
    }

    // MARK: - The device's key

    func testARenewedCertificateOfTheSameKeyIsAccepted() async throws {
        let port = try await turnOn()
        XCTAssertEqual(try ask(on: port).status, 200)
        let first = tablet.identity.certificate
        try await tablet.become(tablet.identity.renewed())
        XCTAssertNotEqual(SecCertificateCopyData(first) as Data, SecCertificateCopyData(tablet.identity.certificate) as Data)
        XCTAssertEqual(text(try ask(on: port)), FakeTablet.page)
    }

    func testAnotherKeyGetsNothingAndTheViewerIsTold() async throws {
        let port = try await turnOn()
        try await tablet.become(FakeIdentity())
        XCTAssertEqual(try ask(on: port).status, 502)
        let reply = try ask("POST", "/api/auth/password", on: port, ["X-CokacRemote-Session": "abc"], body: Self.password)
        XCTAssertEqual(reply.status, 502)
        XCTAssertTrue((reply.json["error"] as? String)?.contains("different key") == true)
        XCTAssertGreaterThan(tablet.connections, 0)
        XCTAssertEqual(tablet.bytes, 0)
    }

    func testTheFingerprintIsReadWithoutSendingARequest() async throws {
        let seen = try await relay.look(at: "127.0.0.1")
        XCTAssertEqual(seen.key, tablet.identity.keyPrint)
        // As the app on the device shows it: SHA-256 of the certificate.
        XCTAssertEqual(seen.fingerprint, tablet.identity.fingerprint)
        XCTAssertEqual(tablet.bytes, 0)
        XCTAssertNotNil(seen.fingerprint.range(of: "^([0-9A-F]{2}:){31}[0-9A-F]{2}$", options: .regularExpression))
    }

    // MARK: - Two hosts under one name

    func testCookiesStayOnTheirSide() async throws {
        let port = try await turnOn()
        tablet.adds = ["Set-Cookie: __Secure-tr_download=tablet; Path=/api/files/download; Secure"]
        let reply = try ask(on: port, ["Cookie": "__Secure-tr_download=mac; sid=other-service; tr_direct=x"])
        XCTAssertEqual(reply.status, 200)
        XCTAssertNil(tablet.requests.first?.headers["cookie"])
        XCTAssertNil(reply.headers["set-cookie"])
    }

    func testTheSignInsOfBothHostsHoldAtOnce() async throws {
        let port = try await turnOn()
        // The host of this Mac, with a password of its own.
        let macPassword = "battery staple"
        let mac = HostHTTPServer(
            webRoot: root, port: 0, handler: { _ in try .json(["name": "mac"]) },
            createUpload: { _, _, _, _, _, _ in throw CancellationError() }, downloadLookup: { _ in nil },
            tailscaleProxyVerifier: { _, _, _ in true })
        let task = Task { try? await mac.run() }
        try await mac.waitUntilListening()
        await mac.setRemoteURL(URL(string: "https://mac.ts.net:7443"))
        try await mac.setPassword(try XCTUnwrap(RemotePassword.verifier(for: macPassword)))
        let listening = await mac.listeningPort
        let macPort = try XCTUnwrap(listening)
        let atMac: [String: String?] = ["Host": "mac.ts.net:7443", "Origin": "https://mac.ts.net:7443"]

        // One browser: whatever cookie one of them sets goes to both.
        var jar: [String] = []
        func call(_ method: String, _ path: String, toMac: Bool, session: String?, body: String = "") throws -> WireResponse {
            var headers: [String: String?] = toMac ? atMac : [:]
            headers["X-CokacRemote-Session"] = .some(session)
            headers["Cookie"] = .some(jar.isEmpty ? nil : jar.joined(separator: "; "))
            let reply = try ask(method, path, on: toMac ? macPort : port, headers, body: body)
            if let cookie = reply.headers["set-cookie"] { jar.append(String(cookie.split(separator: ";")[0])) }
            return reply
        }
        let first = try XCTUnwrap(try call("POST", "/api/auth/password", toMac: true, session: nil, body: macPassword).json["session"] as? String)
        let second = try XCTUnwrap(try call("POST", "/api/auth/password", toMac: false, session: nil, body: Self.password).json["session"] as? String)
        XCTAssertEqual(try call("POST", "/api/auth/download", toMac: true, session: first).status, 200)
        XCTAssertFalse(jar.isEmpty)
        for _ in 0..<2 {
            XCTAssertEqual(try call("POST", "/api/auth/ping", toMac: true, session: first).status, 200)
            XCTAssertEqual(try call("POST", "/api/auth/ping", toMac: false, session: second).status, 200)
        }
        // Neither opens the other, and the one password does not open the other host.
        XCTAssertEqual(try call("POST", "/api/auth/ping", toMac: true, session: second).status, 401)
        XCTAssertEqual(try call("POST", "/api/auth/ping", toMac: false, session: first).status, 401)
        XCTAssertEqual(try call("POST", "/api/auth/password", toMac: false, session: nil, body: macPassword).status, 401)
        // Signing out of one leaves the other.
        XCTAssertEqual(try call("POST", "/api/auth/logout", toMac: false, session: second).status, 200)
        XCTAssertEqual(try call("POST", "/api/auth/ping", toMac: true, session: first).status, 200)
        XCTAssertFalse(tablet.requests.contains { $0.headers["cookie"] != nil })
        await mac.stop()
        task.cancel()
    }

    // MARK: - Attempts and the log

    func testTheDeviceIsToldNoAddressAndCountsAllViewersAsOne() async throws {
        let port = try await turnOn()
        for index in 1...5 {
            let reply = try ask("POST", "/api/auth/password", on: port, ["X-Forwarded-For": "100.64.0.\(index)", "X-Real-IP": "100.64.0.\(index)"], body: "wrong password")
            XCTAssertEqual(reply.status, 401)
        }
        let reply = try ask("POST", "/api/auth/password", on: port, ["X-Forwarded-For": "100.64.0.77"], body: Self.password)
        XCTAssertEqual(reply.status, 429)
        XCTAssertGreaterThan(Int(reply.headers["retry-after"] ?? "") ?? 0, 0)
        for request in tablet.requests {
            for name in request.headers.keys {
                XCTAssertFalse(name.hasPrefix("x-forwarded") || name == "forwarded" || name == "x-real-ip" || name.hasPrefix("tailscale"), name)
            }
        }
    }

    /// A password manager that goes by the name alone may have offered it.
    func testThePasswordOfTheMacDoesNotReachTheDevice() async throws {
        relay = makeRelay(timeout: 20) // Each password takes seconds in a debug build on a busy Mac.
        let port = try await turnOn()
        for own in ["the password of the Mac", "and its next one"] {
            try SettingsStore.update(at: settings) { $0["remotePassword"] = RemotePassword.verifier(for: own) }
            let wrong = try ask("POST", "/api/auth/password", on: port, body: "wrong password")
            let reply = try ask("POST", "/api/auth/password", on: port, body: own)
            // The answer does not say that it was the Mac's either. Nobody can try passwords of the Mac here.
            XCTAssertEqual(reply.status, 401)
            XCTAssertEqual(reply.body, wrong.body)
            XCTAssertEqual(reply.headers, wrong.headers)
            XCTAssertFalse(tablet.requests.contains { $0.body.contains(own) })
        }
        XCTAssertEqual(tablet.requests.count, 4)
        XCTAssertEqual(Set(tablet.requests.map(\.body)).count, 3)
        XCTAssertEqual(try ask("POST", "/api/auth/password", on: port, body: Self.password).status, 200)
        // The Mac host goes on with its password when the settings cannot be read any more. So does this.
        try Data("{".utf8).write(to: settings)
        XCTAssertEqual(try ask("POST", "/api/auth/password", on: port, body: "and its next one").status, 401)
        XCTAssertFalse(tablet.requests.contains { $0.body.contains("and its next one") })
    }

    /// The device sees what arrives, so it could try passwords of the Mac here itself. Its answers count for nothing.
    func testAttemptsAreLimitedWhateverTheDeviceSays() async throws {
        try SettingsStore.update(at: settings) { $0["remotePassword"] = RemotePassword.verifier(for: "the password of the Mac") }
        relay = makeRelay(timeout: 20)
        let port = try await turnOn()
        // The first wait is over in 2 seconds, which may be less than an attempt takes here. Each is twice as long.
        var reply = try ask("POST", "/api/auth/password", on: port, body: Self.password), passed = 0
        while reply.status == 200, passed < 9 {
            passed += 1
            reply = try ask("POST", "/api/auth/password", on: port, body: Self.password)
        }
        XCTAssertGreaterThanOrEqual(passed, 5)
        XCTAssertEqual(reply.status, 429)
        XCTAssertEqual(reply.json["code"] as? String, "password-wait")
        XCTAssertGreaterThan(Int(reply.headers["retry-after"] ?? "") ?? 0, 0)
        XCTAssertEqual(tablet.requests.count, passed)
        XCTAssertEqual(try ask("POST", "/api/auth/password", on: port, ["X-Forwarded-For": "100.64.0.77"], body: Self.password).status, 200)
    }

    func testSignInsAreRecordedWithTheViewersAddressAndWithoutSecrets() async throws {
        let port = try await turnOn()
        XCTAssertEqual(try ask("POST", "/api/auth/password", on: port, ["X-Forwarded-For": "100.64.0.8"], body: "wrong password").status, 401)
        // The last one is Tailscale's; what a viewer writes comes before it.
        let reply = try ask("POST", "/api/auth/password", on: port, ["X-Forwarded-For": "100.64.0.1, 100.64.0.9"], body: Self.password)
        let session = try XCTUnwrap(reply.json["session"] as? String)
        XCTAssertEqual(try ask("POST", "/api/auth/logout", on: port, ["X-CokacRemote-Session": session]).status, 200)
        log.flush(writingRepeats: true)
        let lines = log.tail(50)
        XCTAssertTrue(lines.contains { $0.contains("login-failed") && $0.contains("peer=100.64.0.8") && $0.contains("tablet=my-tablet") }, "\(lines)")
        XCTAssertTrue(lines.contains { $0.contains("login-ok") && $0.contains("peer=100.64.0.9") && $0.contains("tablet=my-tablet") }, "\(lines)")
        XCTAssertTrue(lines.contains { $0.contains("logout") && $0.contains("tablet=my-tablet") }, "\(lines)")

        for file in try FileManager.default.subpathsOfDirectory(atPath: root.path) {
            guard let data = try? Data(contentsOf: root.appendingPathComponent(file)) else { continue }
            for secret in [Self.password, "wrong password", session] {
                XCTAssertNil(data.range(of: Data(secret.utf8)), "\(file) holds a secret")
            }
        }
    }

    // MARK: - When the device does not answer

    /// Turning on another device waits for Tailscale's command. Those who are connected must not.
    func testASlowTailscaleHoldsUpNoViewer() async throws {
        let port = try await turnOn()
        tailscale.slow = true
        let sync = Task { [relay] in try await relay!.sync(macHost: "mac.ts.net") }
        try await Task.sleep(for: .milliseconds(300))
        let start = Date()
        XCTAssertEqual(try ask(on: port).status, 200)
        XCTAssertLessThan(Date().timeIntervalSince(start), 1.5)
        try await sync.value
    }

    func testAViewerIsToldThatNothingIsShared() async throws {
        let port = try await turnOn()
        tablet.stop() // The app is closed, the device is on.
        XCTAssertEqual(try ask("GET", "/", on: port).status, 200) // The page, which shows the reason.
        let reply = try ask(on: port)
        XCTAssertEqual(reply.status, 502)
        let reason = try XCTUnwrap(reply.json["error"] as? String)
        XCTAssertTrue(reason.contains("my-tablet") && reason.contains("start sharing"), reason)
        let korean = try XCTUnwrap(try ask(on: port, ["Accept-Language": "ko-KR,ko;q=0.9,en;q=0.8"]).json["error"] as? String)
        XCTAssertTrue(korean.contains("공유를 시작"), korean)
    }

    func testAViewerIsToldThatTheDeviceDoesNotAnswer() async throws {
        await relay.stop()
        relay = makeRelay(timeout: 2)
        let port = try await turnOn()
        tablet.silent = true
        let start = Date()
        let reply = try ask(on: port)
        XCTAssertEqual(reply.status, 502)
        XCTAssertLessThan(Date().timeIntervalSince(start), 5, "only an answer that goes on coming may take three times as long")
        let reason = try XCTUnwrap(reply.json["error"] as? String)
        XCTAssertTrue(reason.contains("does not answer") && reason.contains("Tailscale"), reason)
    }

    /// Here something else has the port. It is the same when macOS does not let the two agree.
    func testAViewerIsToldThatNoSecureConnectionCameAbout() async throws {
        let port = try await turnOn()
        tablet.speaksTLS = false
        try await tablet.become(tablet.identity)
        let reply = try ask(on: port)
        XCTAssertEqual(reply.status, 502)
        let reason = try XCTUnwrap(reply.json["error"] as? String)
        XCTAssertTrue(reason.contains("my-tablet") && reason.contains("secure connection"), reason)
        let korean = try XCTUnwrap(try ask(on: port, ["Accept-Language": "ko-KR"]).json["error"] as? String)
        XCTAssertTrue(korean.contains("보안 연결"), korean)
    }

    func testTheNameOfTheDeviceIsOnlyText() async throws {
        var named = try choice()
        named.name = #""><script>alert(1)</script>&"#
        try await relay.turnOn(named, macHost: "mac.ts.net")
        let listening = await relay.listeningPort
        let page = text(try ask("GET", "/", on: try XCTUnwrap(listening)))
        XCTAssertTrue(page.contains(#"data-device="&quot;>&lt;script>alert(1)&lt;/script>&amp;" lang"#), page)
    }

    // MARK: - Inside of the app

    /// macOS holds what the app asks another device to App Transport Security, but not what these tests ask
    /// this Mac itself. So here the requests come from a bundle with the app's Info.plist, in which this Mac
    /// is no longer an exception.
    func testTheAppMayAskTheDevice() async throws {
        let macos = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
        var info = try XCTUnwrap(NSDictionary(contentsOf: macos.appendingPathComponent("Packaging/Info.plist")) as? [String: Any])
        XCTAssertNil(info["NSAppTransportSecurity"], "it protects the other requests of the app")
        info["NSAppTransportSecurity"] = ["NSAllowsLocalNetworking": false]
        info["CFBundleIdentifier"] = "test.tablet-relay"

        let contents = root.appendingPathComponent("Test.app/Contents"), app = contents.appendingPathComponent("MacOS/CokacRemote")
        try FileManager.default.createDirectory(at: app.deletingLastPathComponent(), withIntermediateDirectories: true)
        try (info as NSDictionary).write(to: contents.appendingPathComponent("Info.plist"))
        let main = root.appendingPathComponent("main.swift")
        try Data("""
            import Foundation
            import Security
            let port = Int(CommandLine.arguments[1])!
            func ask(_ method: String, _ path: String, _ body: String = "", accept: Bool = true) async {
                do {
                    let http = PinnedHTTP(host: "127.0.0.1", port: port, timeout: 5) { _ in accept }
                    print(path, try await http.send(method, path, body: Data(body.utf8)).status)
                } catch { print(path, error) }
            }
            await ask("GET", "/api/status")
            await ask("POST", "/api/auth/password", "\(Self.password)")
            await ask("POST", "/api/offer", "v=0")
            await ask("GET", "/another-key", accept: false)

            // What macOS does not let through here. Without it the rest would show nothing.
            final class Accepting: NSObject, URLSessionDelegate {
                func urlSession(
                    _ session: URLSession, didReceive challenge: URLAuthenticationChallenge,
                    completionHandler: @escaping (URLSession.AuthChallengeDisposition, URLCredential?) -> Void
                ) { completionHandler(.useCredential, URLCredential(trust: challenge.protectionSpace.serverTrust!)) }
            }
            let session = URLSession(configuration: .ephemeral, delegate: Accepting(), delegateQueue: nil)
            do {
                _ = try await session.data(from: URL(string: "https://127.0.0.1:\\(port)/")!)
                print("URLSession may")
            } catch { print("URLSession", (error as NSError).code) }
            """.utf8).write(to: main)
        let source = macos.appendingPathComponent("Sources/CokacRemote/PinnedHTTP.swift")
        let compiler = try run("/usr/bin/xcrun", "swiftc", "-o", app.path, main.path, source.path)
        guard FileManager.default.isExecutableFile(atPath: app.path) else { return XCTFail(compiler) }
        XCTAssertEqual(try run(app.path, "\(tablet.port)").split(separator: "\n"), [
            "/api/status 200", "/api/auth/password 200", "/api/offer 200", "/another-key Untrusted()",
            "URLSession \(URLError.secureConnectionFailed.rawValue)",
        ])
        XCTAssertEqual(tablet.requests.map(\.line), ["GET /api/status HTTP/1.1", "POST /api/auth/password HTTP/1.1", "POST /api/offer HTTP/1.1"])
        XCTAssertEqual(tablet.requests.last?.body, "v=0")
    }

    private func run(_ program: String, _ arguments: String...) throws -> String {
        let process = Process(), output = Pipe()
        process.executableURL = URL(fileURLWithPath: program)
        process.arguments = arguments
        process.standardOutput = output
        process.standardError = output
        try process.run()
        defer { process.waitUntilExit() }
        return String(decoding: output.fileHandleForReading.readDataToEndOfFile(), as: UTF8.self)
    }

    // MARK: - The dialog

    /// While the user compares fingerprints, this host must go on serving its own viewers.
    @MainActor func testAnOpenDialogDoesNotStopTheMainQueue() async {
        _ = NSApplication.shared // Makes the mode of an open alert one of those that serve the main queue.
        let wentOn = Flag(false)
        let went = await TabletRelayDialog.outsideOfTasks {
            DispatchQueue.main.async { wentOn.value = true }
            let end = Date(timeIntervalSinceNow: 2)
            while !wentOn.value && Date() < end { RunLoop.current.run(mode: .modalPanel, before: Date(timeIntervalSinceNow: 0.05)) }
            return wentOn.value
        }
        XCTAssertTrue(went)
    }

    private func failure(_ body: () async throws -> Void) async -> String? {
        do { try await body(); return nil } catch { return error.localizedDescription }
    }
}

private final class Flag: @unchecked Sendable {
    private let lock = NSLock()
    private var stored: Bool
    init(_ value: Bool) { stored = value }
    var value: Bool {
        get { lock.withLock { stored } }
        set { lock.withLock { stored = newValue } }
    }
}

/// Stands in for the `tailscale` command: a folder with a file for each port that is served, which
/// has the target and the name of this Mac at that time.
private final class FakeTailscale {
    let path: String
    private let folder: URL
    private let journal: URL
    private let failing: URL
    private let open: URL
    private let slowing: URL
    private let named: URL
    private let addressed: URL

    init(in root: URL) throws {
        folder = root.appendingPathComponent("routes")
        journal = root.appendingPathComponent("changes.log")
        failing = root.appendingPathComponent("broken")
        open = root.appendingPathComponent("funnel")
        slowing = root.appendingPathComponent("slow")
        named = root.appendingPathComponent("name")
        addressed = root.appendingPathComponent("addresses")
        path = root.appendingPathComponent("tailscale").path
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        let script = """
        #!/bin/sh
        [ -e "\(failing.path)" ] && { echo "tailscale is stopped" >&2; exit 1; }
        [ -e "\(slowing.path)" ] && sleep 3
        cd "\(folder.path)" || exit 1
        read -r name < "\(named.path)"
        read -r own < "\(addressed.path)"
        if [ "$*" = "status --json" ]; then
            echo "{\\"BackendState\\":\\"Running\\",\\"Self\\":{\\"ID\\":\\"1\\",\\"DNSName\\":\\"$name.\\",\\"OS\\":\\"macOS\\",\\"Online\\":true,\\"TailscaleIPs\\":[$own]}}"
            exit 0
        fi
        if [ "$*" = "serve status --json" ]; then
            tcp=""; web=""
            for port in $(ls); do
                read -r target at < "$port"
                tcp="$tcp,\\"$port\\":{\\"HTTPS\\":true}"
                web="$web,\\"$at:$port\\":{\\"Handlers\\":{\\"/\\":{\\"Proxy\\":\\"$target\\"}}}"
            done
            [ -e "\(open.path)" ] && echo "{\\"AllowFunnel\\":{\\"$name:7444\\":true}," || echo "{"
            echo "\\"TCP\\":{${tcp#,}},\\"Web\\":{${web#,}}}"
            exit 0
        fi
        echo "$*" >> "\(journal.path)"
        case "$1 $2 $3" in
            "serve --bg --https="*) echo "$4 $name" > "${3#--https=}" ;;
            "serve --https="*" off")
                port="${2#--https=}"
                read -r target at < "$port"
                [ "$at" = "$name" ] || { echo "error: handler does not exist" >&2; exit 1; }
                rm "$port" ;;
            *) echo "unexpected: $*" >&2; exit 1 ;;
        esac
        """
        try Data(script.utf8).write(to: URL(fileURLWithPath: path))
        try FileManager.default.setAttributes([.posixPermissions: 0o755], ofItemAtPath: path)
        name = "mac.ts.net"
        try Data("\n".utf8).write(to: addressed)
        routes["443"] = "http://127.0.0.1:8765"
        routes["7443"] = "http://127.0.0.1:17581"
    }

    var name: String {
        get { ((try? String(contentsOf: named, encoding: .utf8)) ?? "").trimmingCharacters(in: .newlines) }
        set { try? Data((newValue + "\n").utf8).write(to: named) }
    }

    /// Of this Mac on Tailscale.
    var addresses: [String] = [] {
        didSet { try? Data((addresses.map { "\"\($0)\"" }.joined(separator: ",") + "\n").utf8).write(to: addressed) }
    }

    /// What is served, by port.
    var routes: [String: String] {
        get {
            var all: [String: String] = [:]
            for name in (try? FileManager.default.contentsOfDirectory(atPath: folder.path)) ?? [] {
                all[name] = (try? String(contentsOf: folder.appendingPathComponent(name), encoding: .utf8))?
                    .split(separator: " ").first.map(String.init)
            }
            return all
        }
        set {
            let before = routes
            for port in Set(before.keys).union(newValue.keys) where before[port] != newValue[port] {
                let file = folder.appendingPathComponent(port)
                if let target = newValue[port] { try? Data("\(target) \(name)\n".utf8).write(to: file) }
                else { try? FileManager.default.removeItem(at: file) }
            }
        }
    }

    /// Every command that was to change something.
    var changes: [String] {
        ((try? String(contentsOf: journal, encoding: .utf8)) ?? "").split(separator: "\n").map(String.init)
    }

    var broken: Bool { get { flag(failing) } set { setFlag(failing, newValue) } }
    /// Whether port 7444 is open to the internet.
    var funnel: Bool { get { flag(open) } set { setFlag(open, newValue) } }
    var slow: Bool { get { flag(slowing) } set { setFlag(slowing, newValue) } }

    private func flag(_ file: URL) -> Bool { FileManager.default.fileExists(atPath: file.path) }
    private func setFlag(_ file: URL, _ value: Bool) {
        if value { FileManager.default.createFile(atPath: file.path, contents: nil) } else { try? FileManager.default.removeItem(at: file) }
    }
}

// In the Security framework, but not in its headers. It needs no keychain.
@_silgen_name("SecIdentityCreate")
private func makeSecIdentity(_ allocator: CFAllocator?, _ certificate: SecCertificate, _ key: SecKey) -> SecIdentity?

/// A key and a certificate that it signed itself, as an Android device makes them.
private struct FakeIdentity: @unchecked Sendable {
    private let key: SecKey
    let certificate: SecCertificate

    init(key: SecKey? = nil) throws {
        // The last one only chooses the kind of key that an identity can have. It is not stored.
        let attributes = [
            kSecAttrKeyType: kSecAttrKeyTypeECSECPrimeRandom, kSecAttrKeySizeInBits: 256, kSecUseDataProtectionKeychain: true,
        ] as CFDictionary
        self.key = try key ?? XCTUnwrap(SecKeyCreateRandomKey(attributes, nil))
        let point = try XCTUnwrap(SecKeyCopyPublicKey(self.key).flatMap { SecKeyCopyExternalRepresentation($0, nil) }) as Data
        func der(_ tag: UInt8, _ parts: Data...) -> Data {
            let body = parts.reduce(Data(), +)
            let low = UInt8(body.count & 0xFF)
            let length = body.count < 128 ? [low] : body.count < 256 ? [0x81, low] : [0x82, UInt8(body.count >> 8), low]
            return Data([tag] + length) + body
        }
        let signs = der(0x30, der(0x06, Data([0x2A, 0x86, 0x48, 0xCE, 0x3D, 0x04, 0x03, 0x02])))
        let name = der(0x30, der(0x31, der(0x30, der(0x06, Data([0x55, 0x04, 0x03])), der(0x0C, Data("CokacRemote".utf8)))))
        let body = der(
            0x30,
            der(0xA0, der(0x02, Data([2]))),
            der(0x02, Data([1] + (0..<15).map { _ in UInt8.random(in: 0...255) })),
            signs, name,
            der(0x30, der(0x17, Data("260101000000Z".utf8)), der(0x17, Data("270201000000Z".utf8))),
            name,
            der(0x30,
                der(0x30, der(0x06, Data([0x2A, 0x86, 0x48, 0xCE, 0x3D, 0x02, 0x01])), der(0x06, Data([0x2A, 0x86, 0x48, 0xCE, 0x3D, 0x03, 0x01, 0x07]))),
                der(0x03, Data([0]) + point)))
        let signature = try XCTUnwrap(SecKeyCreateSignature(self.key, .ecdsaSignatureMessageX962SHA256, body as CFData, nil)) as Data
        certificate = try XCTUnwrap(SecCertificateCreateWithData(nil, der(0x30, body, signs, der(0x03, Data([0]) + signature)) as CFData))
    }

    /// Another certificate for the same key.
    func renewed() throws -> FakeIdentity { try FakeIdentity(key: key) }

    var keyPrint: String? { TabletRelay.keyPrint(certificate) }
    var fingerprint: String { TabletRelay.fingerprint(certificate) }
    var tls: sec_identity_t? { makeSecIdentity(nil, certificate, key).flatMap { sec_identity_create($0) } }
}

/// The HTTPS server of an Android device, with the password code that it shares with this Mac.
private final class FakeTablet: @unchecked Sendable {
    struct Seen { let line: String; let headers: [String: String]; let body: String }
    static let page = "<!doctype html><title>tablet</title>"

    private let queue = DispatchQueue(label: "fake-tablet")
    private let password = RemotePassword(record: RemotePassword.verifier(for: "correct horse")!)
    private var listener: NWListener?
    private var open: [NWConnection] = []
    private var state = (requests: [Seen](), connections: 0, bytes: 0, silent: false, drips: false, dropsNext: false, adds: [String](), status: 200, body: Data?.none)
    private(set) var identity: FakeIdentity
    private(set) var port: UInt16 = 0
    /// Holds from the next `become`.
    var speaksTLS = true

    init(_ identity: FakeIdentity) async throws {
        self.identity = identity
        try await listen()
    }

    /// What arrived inside of TLS.
    var requests: [Seen] { queue.sync { state.requests } }
    var bytes: Int { queue.sync { state.bytes } }
    var connections: Int { queue.sync { state.connections } }
    var silent: Bool { get { queue.sync { state.silent } } set { queue.sync { state.silent = newValue } } }
    /// Its answers never end.
    var drips: Bool { get { queue.sync { state.drips } } set { queue.sync { state.drips = newValue } } }
    var dropsNext: Bool { get { queue.sync { state.dropsNext } } set { queue.sync { state.dropsNext = newValue } } }
    /// What it answers outside of the sign-in.
    var adds: [String] { get { queue.sync { state.adds } } set { queue.sync { state.adds = newValue } } }
    var status: Int { get { queue.sync { state.status } } set { queue.sync { state.status = newValue } } }
    var body: Data? { get { queue.sync { state.body } } set { queue.sync { state.body = newValue } } }

    func become(_ next: FakeIdentity) async throws {
        stop()
        identity = next
        queue.sync { state.bytes = 0; state.connections = 0; state.requests = [] }
        try await listen()
    }

    func stop() {
        queue.sync {
            listener?.cancel()
            listener = nil
            open.forEach { $0.forceCancel() }
            open = []
        }
    }

    private func listen() async throws {
        let tls = NWProtocolTLS.Options()
        sec_protocol_options_set_local_identity(tls.securityProtocolOptions, try XCTUnwrap(identity.tls))
        let parameters = NWParameters(tls: speaksTLS ? tls : nil)
        parameters.allowLocalEndpointReuse = true
        parameters.requiredLocalEndpoint = .hostPort(host: "127.0.0.1", port: NWEndpoint.Port(rawValue: port)!)
        // The old listener may take a moment to let go of the port.
        for attempt in 0..<50 {
            let next = try NWListener(using: parameters)
            next.newConnectionHandler = { [weak self] in self?.accept($0) }
            let ready: Bool = await withCheckedContinuation { continuation in
                let told = Flag(false)
                next.stateUpdateHandler = { state in
                    guard !told.value else { return }
                    switch state {
                    case .ready: told.value = true; continuation.resume(returning: true)
                    case .failed, .waiting: told.value = true; continuation.resume(returning: false)
                    default: break
                    }
                }
                next.start(queue: queue)
            }
            if ready {
                queue.sync { listener = next }
                port = try XCTUnwrap(next.port?.rawValue)
                return
            }
            next.cancel()
            if attempt == 49 { throw SocketFailure("listen") }
            try await Task.sleep(for: .milliseconds(20))
        }
    }

    private func accept(_ connection: NWConnection) {
        state.connections += 1
        open.append(connection)
        connection.start(queue: queue)
        if !speaksTLS { connection.send(content: Data("HTTP/1.1 400 \r\n\r\n".utf8), completion: .idempotent) }
        read(connection, Data())
    }

    private func read(_ connection: NWConnection, _ before: Data) {
        connection.receive(minimumIncompleteLength: 1, maximumLength: 1 << 20) { [weak self] data, _, complete, error in
            guard let self else { return }
            self.state.bytes += data?.count ?? 0
            var all = before + (data ?? Data())
            while let request = self.next(&all) {
                if self.state.dropsNext {
                    self.state.dropsNext = false
                    return connection.forceCancel()
                }
                self.state.requests.append(request)
                if self.state.drips { self.drip(Data("HTTP/1.1 200 \r\ncontent-length: 999\r\n\r\n".utf8), on: connection) } else if !self.state.silent { connection.send(content: self.answer(request), completion: .idempotent) }
            }
            if complete || error != nil { connection.cancel() } else { self.read(connection, all) }
        }
    }

    private func drip(_ data: Data, on connection: NWConnection) {
        connection.send(content: data, completion: .contentProcessed { [weak self] error in
            guard error == nil else { return }
            self?.queue.asyncAfter(deadline: .now() + 0.2) { self?.drip(Data("x".utf8), on: connection) }
        })
    }

    private func next(_ data: inout Data) -> Seen? {
        guard let end = data.range(of: Data("\r\n\r\n".utf8)) else { return nil }
        let lines = String(decoding: data[..<end.lowerBound], as: UTF8.self).components(separatedBy: "\r\n")
        var headers: [String: String] = [:]
        for line in lines.dropFirst() {
            let parts = line.split(separator: ":", maxSplits: 1)
            headers[parts[0].lowercased()] = parts.count > 1 ? parts[1].trimmingCharacters(in: .whitespaces) : ""
        }
        let length = Int(headers["content-length"] ?? "0") ?? 0
        guard data.distance(from: end.upperBound, to: data.endIndex) >= length else { return nil }
        let stop = data.index(end.upperBound, offsetBy: length)
        defer { data = Data(data[stop...]) }
        return Seen(line: lines[0], headers: headers, body: String(decoding: data[end.upperBound..<stop], as: UTF8.self))
    }

    private func answer(_ request: Seen) -> Data {
        let parts = request.line.split(separator: " ").map(String.init)
        var status = state.status, body = state.body ?? Data(Self.page.utf8), more = state.adds.map { $0 + "\r\n" }.joined()
        if [204, 304].contains(status) { body = Data() }
        if parts[1].hasPrefix("/api/auth/") {
            // To the device every viewer has the address of the Mac.
            let reply = password.route(peer: "100.64.0.1", method: parts[0], path: parts[1],
                                       session: request.headers["x-cokacremote-session"] ?? "", cookie: "", body: Data(request.body.utf8)).1
            status = reply?.status ?? 404
            body = reply?.body ?? Data()
            if let wait = reply?.headers["retry-after"] { more += "retry-after: \(wait)\r\n" }
        }
        return Data("HTTP/1.1 \(status) \r\ncontent-type: text/html; charset=utf-8\r\n\(more.contains("Content-Length") ? "" : "content-length: \(body.count)\r\n")\(more)\r\n".utf8) + body
    }
}
