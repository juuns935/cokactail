// No request from another device gets past the remote password.
#include <winsock2.h>
#include <ws2tcpip.h>
#include "HostInternal.h"
#include "WinFs.h"
#include <cstdio>
#include <cstdlib>
#include <functional>
#include <string>
#include <thread>
#include <utility>
#include <vector>

using namespace tv;
using namespace tv::host_detail;

namespace {

int failures = 0;
void check(bool ok, const std::string& what) {
    if (ok) return;
    ++failures;
    std::fprintf(stderr, "FAIL: %s\n", what.c_str());
}

struct Reply {
    int status = 0;
    std::string head, body;
    std::string code() const {
        const auto doc = JsonDoc::parse(body);
        return doc.isObject() ? doc.root().str("code") : std::string{};
    }
};

int gPort = 0;

// Sends one request the way Tailscale Serve hands it to the host. `beforeBody` runs once the
// headers have been sent.
Reply request(const std::string& method, const std::string& path, const std::string& body = {},
              const std::string& token = {}, const std::string& peer = "100.64.0.99",
              const std::string& extra = {}, const std::function<void()>& beforeBody = {}) {
    Reply out;
    SOCKET s = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
    sockaddr_in addr{};
    addr.sin_family = AF_INET;
    addr.sin_port = htons(static_cast<uint16_t>(gPort));
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    if (connect(s, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) != 0) { closesocket(s); return out; }
    std::string head = method + " " + path + " HTTP/1.1\r\nHost: win.ts.net:7443\r\nConnection: close\r\n"
                       "Origin: https://win.ts.net:7443\r\nX-Forwarded-For: " + peer + "\r\n" + extra;
    if (!token.empty()) head += TR_AUTH_HEADER ": " + token + "\r\n";
    head += "Content-Length: " + std::to_string(body.size()) + "\r\n\r\n";
    send(s, head.data(), static_cast<int>(head.size()), 0);
    if (beforeBody) { Sleep(300); beforeBody(); }
    if (!body.empty()) send(s, body.data(), static_cast<int>(body.size()), 0);
    std::string raw;
    char buf[4096];
    for (int n; (n = recv(s, buf, sizeof(buf), 0)) > 0;) raw.append(buf, static_cast<size_t>(n));
    closesocket(s);
    const auto sep = raw.find("\r\n\r\n");
    if (sep == std::string::npos) return out;
    out.head = raw.substr(0, sep);
    out.body = raw.substr(sep + 4);
    out.status = std::atoi(out.head.c_str() + out.head.find(' ') + 1);
    return out;
}

const std::pair<const char*, const char*> kGated[] = {
    {"GET", "/api/status"}, {"HEAD", "/api/status"}, {"GET", "/api/peers"},
    {"POST", "/api/offer"},
    {"GET", "/api/clipboard"}, {"POST", "/api/clipboard"},
    {"GET", "/api/drop-target?x=1&y=1"}, {"POST", "/api/drop-target"},
    {"POST", "/api/files/upload"}, {"GET", "/api/files/download?token=x"},
    {"POST", "/api/displays"}, {"DELETE", "/api/displays/x"},
    {"GET", "/api/displays/x/modes"}, {"POST", "/api/displays/x/mode"},
    {"GET", "/api/sessions/abc/stats"}, {"POST", "/api/sessions/abc/audio"},
    {"POST", "/api/sessions/abc/stream"}, {"POST", "/api/sessions/abc/display"}, {"DELETE", "/api/sessions/abc"},
    {"POST", "/api/update/check"}, {"POST", "/api/update/install"},
    {"POST", "/api/auth/download"}, {"POST", "/api/auth/ping"}, {"POST", "/api/auth/logout"},
    {"POST", "/api/password"}, {"POST", "/api/settings"}, {"POST", "/api/direct"}, {"POST", "/api/auth"},
    // Other spellings of a gated path, and one no handler exists for: refused by default.
    {"GET", "/%61pi/status"}, {"GET", "/api/%73tatus"}, {"GET", "/api/added-later"},
};

void checkGate(const char* when, const char* code, const std::string& token = {}) {
    for (const auto& [method, path] : kGated) {
        const auto r = request(method, path, {}, token);
        const std::string what = std::string(when) + ": " + method + " " + path + " -> " + std::to_string(r.status);
        check(r.status == 401, what);
        if (std::string(method) != "HEAD") check(r.code() == code, what + " code=" + r.code());
    }
    // A path that is not spelled /api/ must not reach an API handler either.
    for (const char* path : {"/API/status", "//api/status", "/./api/status", "/x/../api/status"}) {
        const auto r = request("GET", path, {}, token);
        check(r.status >= 400, std::string(when) + ": GET " + path + " -> " + std::to_string(r.status));
    }
    // What other hosts on the tailnet may ask without a password.
    check(request("GET", "/api/device").status == 200, std::string(when) + ": GET /api/device");
    check(request("GET", "/api/control-state").status == 200, std::string(when) + ": GET /api/control-state");
    check(request("POST", "/api/control-state").status == 200, std::string(when) + ": POST /api/control-state");
    check(request("POST", "/api/wake", "{}").status == 400, std::string(when) + ": POST /api/wake");
    // The page itself is public, the state of this PC is not.
    const auto page = request("GET", "/");
    check(page.status == 200 && page.body.find("<script") != std::string::npos, std::string(when) + ": GET /");
    check(page.body.find("__trInitialStatus") == std::string::npos, std::string(when) + ": GET / holds no status");
}

std::string verifier(const std::string& password) {
    char record[TR_AUTH_RECORD_CAP]{};
    check(tr_password_hash(password.data(), password.size(), record), "hash a password");
    return record;
}

} // namespace

int main() {
    const auto root = fs::join(fs::tempDirectory(), L"CokacRemote-gate-" + std::to_wstring(GetCurrentProcessId()));
    fs::removeAll(root);
    fs::createDirectories(root);
    {
        const std::string html = "<html><script src=app.js></script></html>";
        HANDLE f = CreateFileW(fs::join(root, L"index.html").c_str(), GENERIC_WRITE, 0, nullptr, CREATE_ALWAYS, 0, nullptr);
        DWORD written = 0;
        check(f != INVALID_HANDLE_VALUE && WriteFile(f, html.data(), static_cast<DWORD>(html.size()), &written, nullptr), "write the page");
        CloseHandle(f);
    }

    HostState state(root);
    state.web = root;
    state.localKey = std::string(64, 'a');
    state.localHost = "127.0.0.1:1";
    state.local = [](const Req&) { return false; };
    state.available = [] { return std::vector<Display>{}; };
    state.tailscaleProxyVerifier = [](int, int) { return true; };
    state.net.authority = "win.ts.net:7443";
    for (const char* ip : {"100.64.0.98", "100.64.0.99"}) {
        TailnetPeer peer;
        peer.id = peer.dns = ip;
        peer.ips = {ip};
        state.net.peers.push_back(peer);
    }
    state.auth.reset(tr_auth_create(""));

    http::Server server;
    gPort = server.bind_to_any_port("127.0.0.1");
    check(gPort > 0, "bind");
    state.port = gPort;
    registerTailnetAuth(server, state);
    registerCommonRoutes(server, false, state);
    registerPeersRoute(server, state);
    std::thread serving([&] { server.listen_after_bind(); });

    checkGate("no password set", "password-unset");
    check(request("POST", "/api/auth/password", "anything at all").code() == "password-unset", "sign in with no password set");

    tr_auth_replace(state.auth.get(), verifier("correct horse").c_str());
    checkGate("not signed in", "password-required");
    checkGate("made-up token", "password-required", std::string(64, '0'));

    const auto wrong = request("POST", "/api/auth/password", "wrong horse");
    check(wrong.status == 401 && wrong.code() == "password-invalid", "wrong password");
    std::string token;
    const auto signIn = [&] {
        const auto login = request("POST", "/api/auth/password", "correct horse");
        token = JsonDoc::parse(login.body).root().str("session");
        check(login.status == 200 && token.size() == 64, "right password");
    };
    signIn();
    check(request("GET", "/api/sessions/abc/stats", {}, token).status == 404, "signed in");
    check(request("GET", "/api/sessions/abc/stats", {}, token, "100.64.0.98").status == 401, "token from another device");
    check(request("GET", "/api/sessions/abc/stats", {}, token, "100.64.0.97").status == 403, "device that is not a peer");
    check(request("GET", "/api/sessions/abc/stats", {}, token, "100.64.0.99", "Tailscale-Funnel-Request: ?1\r\n").status == 403,
          "request through Tailscale Funnel");

    // An upload acts while its body arrives. It ends, and leaves nothing, when the sign-in does.
    const auto uploaded = fs::join(root, L"upload");
    for (const char* type : {"file", "directory"}) {
        const auto upload = [&](const std::function<void()>& beforeBody = {}) {
            return request("POST", "/api/files/upload", "hello", token, "100.64.0.99",
                           std::string("X-Filename: upload\r\nX-Entry-Type: ") + type + "\r\n", beforeBody);
        };
        check(upload().status == 200 && fs::exists(uploaded), std::string("upload a ") + type);
        fs::removeAll(uploaded);
        const auto ended = upload([&] { tr_auth_replace(state.auth.get(), verifier("correct horse").c_str()); });
        check(ended.status == 401 && ended.code() == "password-required",
              std::string("signed out before the ") + type + " arrived -> " + std::to_string(ended.status));
        check(!fs::exists(uploaded), std::string("signed out before the ") + type + " arrived: nothing is left");
        fs::removeAll(uploaded);
        signIn();
    }

    // The password changes while the body of an accepted request is still on its way.
    const auto late = request("POST", "/api/sessions/abc/audio", "{}", token, "100.64.0.99", {},
                              [&] { tr_auth_replace(state.auth.get(), verifier("another horse").c_str()); });
    check(late.status == 401 && late.code() == "password-required", "password changed before the body arrived -> " + std::to_string(late.status));
    checkGate("password changed", "password-required", token);

    for (int i = 0; i < 5; ++i) check(request("POST", "/api/auth/password", "guess " + std::to_string(i)).status == 401, "guess");
    const auto blocked = request("POST", "/api/auth/password", "another horse");
    check(blocked.status == 429 && blocked.head.find("Retry-After:") != std::string::npos, "sixth attempt waits");

    server.stop();
    serving.join();
    fs::removeAll(root);
    if (!failures) std::puts("test_password_gate: PASS");
    return failures ? 1 : 0;
}
