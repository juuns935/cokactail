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

    /// Called when the app starts.
    static func removeInBackground() {
        DispatchQueue.global(qos: .utility).async {
            let daemon = SMAppService.daemon(plistName: plistName)
            let done = remove(
                daemonIsRegistered: { daemon.status == .enabled || daemon.status == .requiresApproval },
                jobExists: { FileManager.default.fileExists(atPath: loginWindowJob) },
                askDaemon: { askDaemonToDeleteFiles() },
                unregisterDaemon: { try daemon.unregister() }
            )
            if !done { DispatchQueue.main.async { MainActor.assumeIsolated { showLeftover() } } }
        }
    }

    /// The daemon goes last: without it nothing could delete the files. False if the login
    /// window job is still there.
    static func remove(
        daemonIsRegistered: () -> Bool,
        jobExists: () -> Bool,
        askDaemon: () -> Void,
        unregisterDaemon: () throws -> Void
    ) -> Bool {
        let registered = daemonIsRegistered()
        if registered, jobExists() { askDaemon() }
        guard !jobExists() else { return false }
        if registered {
            do {
                try unregisterDaemon()
            } catch {
                // Tried again at the next start. By then the daemon does nothing.
                NSLog("CokacRemote: the old daemon could not be unregistered: %@", error.localizedDescription)
            }
        }
        return true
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
    /// waits for the answer. Whether it worked shows in the files.
    static func askDaemonToDeleteFiles(socketPath: String = OldRootParts.socketPath) {
        let sock = Darwin.socket(AF_UNIX, SOCK_STREAM, 0)
        guard sock >= 0 else { return }
        defer { Darwin.close(sock) }
        var noSignal: Int32 = 1
        setsockopt(sock, SOL_SOCKET, SO_NOSIGPIPE, &noSignal, socklen_t(MemoryLayout<Int32>.size))
        var limit = timeval(tv_sec: 5, tv_usec: 0)
        setsockopt(sock, SOL_SOCKET, SO_RCVTIMEO, &limit, socklen_t(MemoryLayout<timeval>.size))
        setsockopt(sock, SOL_SOCKET, SO_SNDTIMEO, &limit, socklen_t(MemoryLayout<timeval>.size))

        var address = sockaddr_un()
        address.sun_family = sa_family_t(AF_UNIX)
        let capacity = MemoryLayout.size(ofValue: address.sun_path)
        guard socketPath.utf8.count < capacity else { return }
        _ = withUnsafeMutablePointer(to: &address.sun_path.0) { target in
            socketPath.withCString { strncpy(target, $0, capacity - 1) }
        }
        let connected = withUnsafePointer(to: &address) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                Darwin.connect(sock, $0, socklen_t(MemoryLayout<sockaddr_un>.size))
            }
        }
        guard connected == 0 else { return }
        let request = Array("{\"action\":\"prelogin\",\"op\":\"disable\"}\n".utf8)
        guard Darwin.send(sock, request, request.count, 0) == request.count else { return }
        var reply = [UInt8](repeating: 0, count: 1024)
        while true {
            let count = Darwin.read(sock, &reply, reply.count)
            if count <= 0 || reply.prefix(count).contains(0x0A) { return }
        }
    }

    @MainActor
    private static func showLeftover() {
        let command = "sudo rm -rf " + files.map { "\"\($0)\"" }.joined(separator: " ")
        NonModalAlert.presentError(
            tag: "old-root-parts",
            title: AppLanguage.t("alert.oldPartsTitle"),
            summary: AppLanguage.t("alert.oldPartsBody") + "\n\n" + command,
            context: "Removing the login window host of an earlier version",
            rawError: "\(loginWindowJob) is still there",
            status: "command=\(command)"
        )
    }
}
