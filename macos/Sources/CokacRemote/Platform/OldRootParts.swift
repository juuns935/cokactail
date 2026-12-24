import Darwin
import Foundation
import ServiceManagement

/// Removes what versions up to 1.4.8 may have installed to run as root: the input daemon
/// (Remote Unlock) and the copy of the host for the login window. Neither exists any more,
/// but deleting their code would leave them registered and running on a Mac that had them on.
///
/// The files belong to root. The old daemon, still running after an update, deletes them when
/// asked. If the Mac was restarted in between, macOS starts this program in the daemon's place
/// (`--daemon`), and it deletes them itself. The daemon's plist stays in the app only because
/// macOS needs it to unregister the daemon.
enum OldRootParts {
    static let plistName = "com.cokacdir.cokacremote.daemon.plist"
    static let socketPath = "/var/run/cokacremote/input.sock"
    static let loginWindowJob = "/Library/LaunchAgents/com.cokacdir.cokacremote.prelogin.plist"
    static let files = [
        loginWindowJob,
        "/Library/Application Support/CokacRemote/prelogin.json",
        "/Library/Application Support/CokacRemote/PreLogin.noindex",
    ]

    enum Presence { case missing, present, unreadable }
    /// `unreachable`: nothing listens. After a restart that is this program as the daemon,
    /// which has already deleted the files.
    enum Answer { case deleted, failed, unreachable }
    enum Outcome: Equatable { case clean, filesLeft, daemonLeft(String) }

    /// Called when the app starts.
    static func removeInBackground() {
        DispatchQueue.global(qos: .utility).async {
            let daemon = SMAppService.daemon(plistName: plistName)
            let outcome = remove(
                daemonIsRegistered: { daemon.status == .enabled || daemon.status == .requiresApproval },
                filePresence: { files.map { presence(of: $0) } },
                askDaemon: { askDaemonToDeleteFiles() },
                unregisterDaemon: { try daemon.unregister() }
            )
            guard outcome != .clean else { return }
            DispatchQueue.main.async { MainActor.assumeIsolated { showLeftover(outcome) } }
        }
    }

    /// The daemon goes last: without it nothing could delete the files.
    static func remove(
        daemonIsRegistered: () -> Bool,
        filePresence: () -> [Presence],
        askDaemon: () -> Answer,
        unregisterDaemon: () throws -> Void
    ) -> Outcome {
        let registered = daemonIsRegistered()
        // Any of the files counts, not only the job: the old daemon deletes the job first
        // and may fail after that.
        if registered, filePresence().contains(where: { $0 != .missing }), askDaemon() == .failed {
            return .filesLeft
        }
        guard !filePresence().contains(.present) else { return .filesLeft }
        guard registered else { return .clean }
        do {
            try unregisterDaemon()
        } catch {
            // Tried again at the next start.
            NSLog("CokacRemote: the old daemon could not be unregistered: %@", error.localizedDescription)
            if daemonIsRegistered() { return .daemonLeft(error.localizedDescription) }
        }
        return .clean
    }

    /// The folder of two of the files may be closed to the user: that is not "missing".
    static func presence(of path: String) -> Presence {
        var info = stat()
        if lstat(path, &info) == 0 { return .present }
        return errno == ENOENT || errno == ENOTDIR ? .missing : .unreadable
    }

    /// `--daemon`: runs as root until the app has unregistered it. Ending sooner would only
    /// make launchd start it again.
    static func runAsDaemon() -> Never {
        guard geteuid() == 0 else { exit(1) }
        deleteFiles(files)
        while true { sleep(3600) }
    }

    static func deleteFiles(_ paths: [String]) {
        for path in paths {
            do {
                try FileManager.default.removeItem(atPath: path)
            } catch let error as CocoaError where error.code == .fileNoSuchFile {
                continue
            } catch {
                NSLog("CokacRemote: could not delete %@: %@", path, error.localizedDescription)
            }
        }
    }

    /// Sends the request of the old versions that turned the login window option off, and
    /// waits for the answer.
    static func askDaemonToDeleteFiles(socketPath: String = OldRootParts.socketPath) -> Answer {
        let sock = Darwin.socket(AF_UNIX, SOCK_STREAM, 0)
        guard sock >= 0 else { return .failed }
        defer { Darwin.close(sock) }
        var noSignal: Int32 = 1
        setsockopt(sock, SOL_SOCKET, SO_NOSIGPIPE, &noSignal, socklen_t(MemoryLayout<Int32>.size))
        var limit = timeval(tv_sec: 5, tv_usec: 0)
        setsockopt(sock, SOL_SOCKET, SO_RCVTIMEO, &limit, socklen_t(MemoryLayout<timeval>.size))
        setsockopt(sock, SOL_SOCKET, SO_SNDTIMEO, &limit, socklen_t(MemoryLayout<timeval>.size))

        var address = sockaddr_un()
        address.sun_family = sa_family_t(AF_UNIX)
        let capacity = MemoryLayout.size(ofValue: address.sun_path)
        guard socketPath.utf8.count < capacity else { return .failed }
        _ = withUnsafeMutablePointer(to: &address.sun_path.0) { target in
            socketPath.withCString { strncpy(target, $0, capacity - 1) }
        }
        let connected = withUnsafePointer(to: &address) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                Darwin.connect(sock, $0, socklen_t(MemoryLayout<sockaddr_un>.size))
            }
        }
        guard connected == 0 else { return .unreachable }
        let request = Array("{\"action\":\"prelogin\",\"op\":\"disable\"}\n".utf8)
        guard Darwin.send(sock, request, request.count, 0) == request.count else { return .failed }
        var reply = Data()
        var chunk = [UInt8](repeating: 0, count: 1024)
        while !reply.contains(0x0A), reply.count < 64 * 1024 {
            let count = Darwin.read(sock, &chunk, chunk.count)
            guard count > 0 else { return .failed }
            reply.append(contentsOf: chunk.prefix(count))
        }
        let line = reply.prefix { $0 != 0x0A }
        let fields = (try? JSONSerialization.jsonObject(with: Data(line))) as? [String: Any]
        return fields?["ok"] as? Bool == true ? .deleted : .failed
    }

    @MainActor
    private static func showLeftover(_ outcome: Outcome) {
        let command = "sudo rm -rf " + files.map { "\"\($0)\"" }.joined(separator: " ")
        let summary: String
        let rawError: String
        let status: String
        switch outcome {
        case .clean:
            return
        case .filesLeft:
            summary = AppLanguage.t("alert.oldPartsBody") + "\n\n" + command
            rawError = "Files of the login window host are still there"
            status = "command=\(command)"
        case .daemonLeft(let error):
            summary = AppLanguage.t("alert.oldDaemonBody")
            rawError = error
            status = "plist=\(plistName)"
        }
        NonModalAlert.presentError(
            tag: "old-root-parts",
            title: AppLanguage.t("alert.oldPartsTitle"),
            summary: summary,
            context: "Removing the root parts of an earlier version",
            rawError: rawError,
            status: status
        )
    }
}
