import Foundation
import Network
import os
import Security

/// Requests to a device whose certificate no authority has signed, and which is known by that alone.
///
/// Not with URLSession: from macOS 14 App Transport Security ends such a connection to an IP address of
/// another device, even when the app has accepted the certificate. An exception in Info.plist for the
/// range of addresses that Tailscale uses does not do either. macOS 27.3 takes it for no valid range at
/// times, and the request fails. Network.framework leaves the decision to the app, and nothing changes
/// for the app's other requests.
///
/// The bounds are those of `PeerHTTP`, for the same reasons: an answer has a largest size, a time in which
/// something has to arrive and one in which all of it has to. No redirect is followed. Each request has a
/// connection of its own, so none is sent on one that the device is about to close.
final class PinnedHTTP: Sendable {
    struct Reply: Sendable {
        let status: Int
        let headers: [String: String]
        let body: Data
    }

    /// The other end is not the one that was asked for. Nothing was sent to it.
    struct Untrusted: Error {}
    struct ResponseTooLarge: Error {}
    struct TooManyRequests: Error {}

    private static let maxOpen = 16 // The device takes 64 connections, for its own viewers too.

    private let host: String
    private let port: Int
    private let maxResponseBytes: Int
    private let timeout: TimeInterval
    private let trusts: @Sendable (SecCertificate) -> Bool
    /// Nil once it is closed.
    private let open = OSAllocatedUnfairLock<[ObjectIdentifier: PinnedExchange]?>(initialState: [:])

    /// `trusts` alone decides about the certificate, and no request is sent before it has.
    /// `timeout` is for as long as nothing arrives, three times that for the whole.
    init(
        host: String, port: Int, maxResponseBytes: Int = 64 * 1024, timeout: TimeInterval,
        trusts: @escaping @Sendable (SecCertificate) -> Bool
    ) {
        self.host = host
        self.port = port
        self.maxResponseBytes = maxResponseBytes
        self.timeout = timeout
        self.trusts = trusts
    }

    /// Ends what is open. After it nothing is sent any more.
    func close() {
        let all = open.withLock { open in
            defer { open = nil }
            return open
        }
        all?.values.forEach { $0.cancel() }
    }

    func send(_ method: String, _ path: String, _ headers: [String: String] = [:], body: Data = Data()) async throws -> Reply {
        let lines = ["\(method) \(path) HTTP/1.1", "Host: \(host):\(port)", "Connection: close", "Content-Length: \(body.count)"]
            + headers.map { "\($0): \($1)" }
        guard let port = UInt16(exactly: port).flatMap({ NWEndpoint.Port(rawValue: $0) }), path.utf8.allSatisfy({ $0 > 32 && $0 < 127 }),
              lines.allSatisfy({ !$0.utf8.contains { $0 < 32 || $0 == 127 } }) else { throw URLError(.badURL) }
        let exchange = PinnedExchange(
            Data((lines.joined(separator: "\r\n") + "\r\n\r\n").utf8) + body, to: .hostPort(host: .init(host), port: port),
            maxResponseBytes: maxResponseBytes, timeout: timeout, trusts: trusts)
        try open.withLock { open in
            guard let count = open?.count else { throw CancellationError() }
            guard count < Self.maxOpen else { throw TooManyRequests() }
            open?[ObjectIdentifier(exchange)] = exchange
        }
        defer { open.withLock { _ = $0?.removeValue(forKey: ObjectIdentifier(exchange)) } }
        return try await exchange.run()
    }
}

/// One request and its answer. Everything here happens on `queue`.
private final class PinnedExchange: @unchecked Sendable {
    private static let maxHead = 64 * 1024

    private let request: Data
    private let maxResponseBytes: Int
    private let timeout: TimeInterval
    private let queue = DispatchQueue(label: "pinned-http")
    private var connection: NWConnection!
    private var waiting: CheckedContinuation<PinnedHTTP.Reply, Error>?
    private var ended = false
    private let quiet: DispatchSourceTimer
    private var received = Data()
    private var head: (status: Int, headers: [String: String], end: Int, length: Int)?

    init(
        _ request: Data, to endpoint: NWEndpoint, maxResponseBytes: Int, timeout: TimeInterval,
        trusts: @escaping @Sendable (SecCertificate) -> Bool
    ) {
        self.request = request
        self.maxResponseBytes = maxResponseBytes
        self.timeout = timeout
        quiet = DispatchSource.makeTimerSource(queue: queue)
        let tls = NWProtocolTLS.Options(), options = tls.securityProtocolOptions
        sec_protocol_options_set_min_tls_protocol_version(options, .TLSv12)
        // A resumed connection would show no certificate.
        sec_protocol_options_set_tls_resumption_enabled(options, false)
        sec_protocol_options_set_verify_block(options, { [weak self] _, trust, decide in
            let chain = SecTrustCopyCertificateChain(sec_trust_copy_ref(trust).takeRetainedValue()) as? [SecCertificate]
            let trusted = chain?.first.map(trusts) ?? false
            if !trusted { self?.end(.failure(PinnedHTTP.Untrusted())) }
            decide(trusted)
        }, queue)
        let parameters = NWParameters(tls: tls)
        parameters.preferNoProxies = true
        connection = NWConnection(to: endpoint, using: parameters)
        quiet.setEventHandler { [weak self] in self?.end(.failure(URLError(.timedOut))) }
        quiet.activate()
    }

    func run() async throws -> PinnedHTTP.Reply {
        try await withCheckedThrowingContinuation { continuation in
            queue.async { self.start(continuation) }
        }
    }

    func cancel() {
        queue.async { self.end(.failure(CancellationError())) }
    }

    private func start(_ continuation: CheckedContinuation<PinnedHTTP.Reply, Error>) {
        guard !ended else { return continuation.resume(throwing: CancellationError()) }
        waiting = continuation
        // Holds this object until the end.
        connection.stateUpdateHandler = { state in
            switch state {
            case .ready:
                self.connection.send(content: self.request, completion: .contentProcessed { _ in })
                self.read()
            // Waiting is for better times. A viewer wants to know now.
            case .waiting(let error), .failed(let error): self.end(.failure(error))
            default: break
            }
        }
        expectMore()
        queue.asyncAfter(deadline: .now() + timeout * 3) { [weak self] in self?.end(.failure(URLError(.timedOut))) }
        connection.start(queue: queue)
    }

    private func expectMore() {
        quiet.schedule(deadline: .now() + timeout)
    }

    private func read() {
        connection.receive(minimumIncompleteLength: 1, maximumLength: 64 * 1024) { data, _, isLast, error in
            guard !self.ended else { return }
            self.received.append(data ?? Data())
            do {
                if let reply = try self.reply() { return self.end(.success(reply)) }
            } catch {
                return self.end(.failure(error))
            }
            if isLast || error != nil { return self.end(.failure(error ?? URLError(.networkConnectionLost))) }
            self.expectMore()
            self.read()
        }
    }

    /// Nil until all of it is there.
    private func reply() throws -> PinnedHTTP.Reply? {
        if head == nil {
            guard let blank = received.range(of: Data("\r\n\r\n".utf8)) else {
                guard received.count <= Self.maxHead else { throw PinnedHTTP.ResponseTooLarge() }
                return nil
            }
            guard blank.lowerBound <= Self.maxHead else { throw PinnedHTTP.ResponseTooLarge() }
            let lines = String(decoding: received[..<blank.lowerBound], as: UTF8.self).components(separatedBy: "\r\n")
            var headers: [String: String] = [:]
            for line in lines.dropFirst() {
                let parts = line.split(separator: ":", maxSplits: 1, omittingEmptySubsequences: false)
                headers[parts[0].lowercased()] = parts.last?.trimmingCharacters(in: .whitespaces)
            }
            let first = lines[0].split(separator: " ")
            // The device always says how long its answer is.
            guard first.count > 1, first[0].hasPrefix("HTTP/1."), let status = Int(first[1]),
                  let length = headers["content-length"].flatMap({ Int($0) }), length >= 0 else { throw URLError(.badServerResponse) }
            guard length <= maxResponseBytes else { throw PinnedHTTP.ResponseTooLarge() }
            head = (status, headers, blank.upperBound, length)
        }
        guard let head, received.count - head.end >= head.length else { return nil }
        return .init(status: head.status, headers: head.headers, body: Data(received[head.end..<head.end + head.length]))
    }

    private func end(_ result: Result<PinnedHTTP.Reply, Error>) {
        guard !ended else { return }
        ended = true
        quiet.cancel()
        connection.stateUpdateHandler = nil
        connection.forceCancel()
        waiting?.resume(with: result)
        waiting = nil
    }
}
