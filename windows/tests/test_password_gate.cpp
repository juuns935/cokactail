// No request from another device gets past the remote password.
#include <winsock2.h>
#include <ws2tcpip.h>
#include "HostInternal.h"
#include "WinFs.h"
#include <atomic>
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

// Sends one request the way Tailscale Serve hands it to the host. `extra` may bring its own origin
// and its own framing of the body. `during` runs once the headers and the first `sentBefore` bytes
// of the body have been sent; without a body, once the first piece of the reply has arrived.
Reply request(const std::string& method, const std::string& path, const std::string& body = {},
              const std::string& token = {}, const std::string& peer = "100.64.0.99",
              const std::string& extra = {}, const std::function<void()>& during = {}, size_t sentBefore = 0) {
    Reply out;
    SOCKET s = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
    sockaddr_in addr{};
    addr.sin_family = AF_INET;
    addr.sin_port = htons(static_cast<uint16_t>(gPort));
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    if (connect(s, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) != 0) { closesocket(s); return out; }
    std::string head = method + " " + path + " HTTP/1.1\r\nHost: win.ts.net:7443\r\nConnection: close\r\n"
                       "X-Forwarded-For: " + peer + "\r\n" + extra;
    if (extra.find("Origin:") == std::string::npos) head += "Origin: https://win.ts.net:7443\r\n";
    if (!token.empty()) head += TR_AUTH_HEADER ": " + token + "\r\n";
    if (extra.find("Content-Length:") == std::string::npos && extra.find("Transfer-Encoding:") == std::string::npos)
        head += "Content-Length: " + std::to_string(body.size()) + "\r\n";
    head += "\r\n" + body.substr(0, sentBefore);
    send(s, head.data(), static_cast<int>(head.size()), 0);
    if (during && !body.empty()) { Sleep(300); during(); }
    if (body.size() > sentBefore) send(s, body.data() + sentBefore, static_cast<int>(body.size() - sentBefore), 0);
    std::string raw;
    std::vector<char> buf(65536);
    for (int n; (n = recv(s, buf.data(), static_cast<int>(buf.size()), 0)) > 0;) {
        if (during && body.empty() && raw.empty()) during();
        raw.append(buf.data(), static_cast<size_t>(n));
    }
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
    std::atomic<bool> local{false};
    state.local = [&](const Req&) { return local.load(); };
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
    const auto endSignIn = [&] { tr_auth_replace(state.auth.get(), verifier("correct horse").c_str()); };
    const auto folder = fs::join(root, L"kept");
    const auto uploaded = fs::join(folder, L"new\\upload");
    fs::createDirectories(folder);
    const struct { const char* when; const char* framing; std::string before, after; } cuts[] = {
        {"before anything arrived", "Content-Length: 5", "", "hello"},
        {"part way", "Content-Length: 100", "hello", " again"}, // Refused at this piece, not after waiting for the rest.
        {"after the last piece", "Transfer-Encoding: chunked", "5\r\nhello\r\n", "0\r\n\r\n"},
    };
    for (const std::string type : {"file", "directory"}) {
        const auto headers = "X-Relative-Path: kept/new/upload\r\nX-Entry-Type: " + type + "\r\n";
        check(request("POST", "/api/files/upload", "hello", token, "100.64.0.99", headers).status == 200 && fs::exists(uploaded),
              "upload a " + type);
        fs::removeAll(fs::parentPath(uploaded));
        for (const auto& cut : cuts) {
            const auto what = "signed out " + std::string(cut.when) + " of a " + type;
            const auto ended = request("POST", "/api/files/upload", cut.before + cut.after, token, "100.64.0.99",
                                       headers + cut.framing + "\r\n", [&] {
                check(fs::exists(uploaded) == (type == "file"), what + ": it had begun");
                endSignIn();
            }, cut.before.size());
            check(ended.status == 401 && ended.code() == "password-required", what + " -> " + std::to_string(ended.status));
            check(!fs::exists(fs::parentPath(uploaded)), what + ": nothing is left");
            check(fs::exists(folder), what + ": the folder that was there before stays");
            fs::removeAll(fs::parentPath(uploaded));
            signIn();
        }
    }

    // So does a download, which a link starts with a cookie in place of the token.
    {
        constexpr size_t size = 64 << 20; // More than the connection holds on its way.
        HANDLE f = CreateFileW(fs::join(root, L"\u6587\u4ef6 caf\u00e9.png").c_str(), GENERIC_WRITE, 0, nullptr, CREATE_ALWAYS, 0, nullptr);
        LARGE_INTEGER end{};
        end.QuadPart = size;
        check(f != INVALID_HANDLE_VALUE && SetFilePointerEx(f, end, nullptr, FILE_BEGIN) && SetEndOfFile(f), "write the file to download");
        CloseHandle(f);
        const auto download = [&](const std::function<void()>& during) {
            const auto ticket = request("POST", "/api/auth/download", {}, token).head;
            const auto from = ticket.find(TR_AUTH_COOKIE "=");
            check(from != std::string::npos, "ticket for a download");
            const auto cookie = from == std::string::npos ? "" : ticket.substr(from, ticket.find(';', from) - from);
            return request("GET", "/api/files/download?token=known", {}, {}, "100.64.0.99", "Cookie: " + cookie + "\r\n", during);
        };
        const auto whole = download({});
        check(whole.status == 200 && whole.body.size() == size, "download -> " + std::to_string(whole.body.size()));
        const auto ended = download([&] { check(request("POST", "/api/auth/logout", {}, token).status == 200, "sign out"); });
        check(ended.status == 200 && ended.body.size() < size, "signed out during a download -> " + std::to_string(ended.body.size()));
        signIn();
    }

    // Other hosts pass a wake on without the password, but not without end.
    const auto wake = [&](const char* peer, const char* extra = "") {
        return request("POST", "/api/wake", "{}", {}, peer, extra).status;
    };
    for (int i = 1; i <= 20; ++i) check(wake("100.64.0.98") == 400, "wake request " + std::to_string(i));
    check(wake("100.64.0.98") == 429, "wake request 21 waits");
    check(wake("100.64.0.99") == 400, "wake request from another device");
    local = true;
    check(wake("100.64.0.98", "Origin: http://win.ts.net:7443\r\n") == 400, "wake request from this PC");
    local = false;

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
