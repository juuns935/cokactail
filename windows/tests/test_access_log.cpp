#include <winsock2.h>
#include "AccessLog.h"
#include "HostInternal.h"
#include "HttpClient.h"
#include "WinFs.h"
#include <windows.h>
#include <cstdio>
#include <cstdlib>
#include <string>
#include <thread>
#include <vector>

#define CHECK(cond)                                                                                \
    do {                                                                                           \
        if (!(cond)) {                                                                             \
            std::fprintf(stderr, "FAIL %s:%d: %s\n", __FILE__, __LINE__, #cond);                   \
            std::exit(1);                                                                          \
        }                                                                                          \
    } while (0)

using tv::AccessLog;
using namespace std::chrono_literals;
namespace fs = tv::fs;

static std::vector<std::string> events(AccessLog& log) {
    auto lines = log.tail(10000);
    for (auto& l : lines) l.erase(0, l.find(' ') + 1);
    return lines;
}
static bool endsWith(const std::string& s, const char* suffix) { return s.ends_with(suffix); }

int main() {
    const auto root = fs::join(fs::tempDirectory(), L"CokacRemote-access-log-" + std::to_wstring(GetCurrentProcessId()));
    fs::removeAll(root);
    auto file = [&](const wchar_t* name) { return fs::join(fs::join(root, name), L"access.log"); };

    // One event is one line, and a name chosen by another machine cannot forge one.
    CHECK(endsWith(AccessLog::line("login-ok", {{"peer", "100.64.0.9"}, {"empty", ""}}), " login-ok peer=100.64.0.9"));
    CHECK(endsWith(AccessLog::line("s", {{"name", "Kim's \"PC\" mini"}, {"x", "a=b"}}), " s name=\"Kim's 'PC' mini\" x=\"a=b\""));
    CHECK(endsWith(AccessLog::line("s", {{"name", "x\nlogin-ok\r\xE2\x80\xA8\xC2\x85\xFF"}}), " s name=x?login-ok????"));
    CHECK(endsWith(AccessLog::line("s", {{"name", "\xEC\xA7\x91"}}), " s name=\xEC\xA7\x91"));
    const auto stamp = AccessLog::line("s", {});
    CHECK(stamp.size() >= 22 && stamp[4] == '-' && stamp[10] == 'T' && (stamp[19] == 'Z' || stamp[22] == ':'));

    {   // Nothing is ever deleted, and tail reads back through every file.
        AccessLog log(file(L"rotate"), 400);
        for (int i = 0; i < 30; ++i) log.record("login-failed", {{"peer", "100.64.0.1"}, {"n", std::to_string(i)}});
        int files = 0;
        fs::forEachDirEntry(fs::join(root, L"rotate"), [&](const fs::DirEntry& e) {
            uint64_t size = 0;
            CHECK(fs::fileSize(fs::join(fs::join(root, L"rotate"), e.name), size) && size <= 400);
            ++files;
            return true;
        });
        CHECK(files >= 3);
        const auto all = log.tail(1000);
        CHECK(all.size() == 30);
        for (int i = 0; i < 30; ++i) CHECK(endsWith(all[i], ("n=" + std::to_string(i)).c_str()));
        const auto last = log.tail(5);
        CHECK(last.size() == 5 && endsWith(last[0], "n=25") && endsWith(last[4], "n=29"));
        CHECK(log.tail(0).empty());
        CHECK(AccessLog(file(L"missing")).tail(3).empty());
    }
    {   // An event repeated at will costs one line and is still counted.
        AccessLog log(file(L"repeat"), 1048576, 60s);
        for (int i = 0; i < 2000; ++i)
            log.recordRepeating("login-blocked", {{"peer", "100.64.0.66"}, {"retry-after", std::to_string(i % 64)}}, "retry-after");
        log.recordRepeating("login-blocked", {{"peer", "100.64.0.67"}, {"retry-after", "3"}}, "retry-after");
        CHECK(events(log).size() == 2);
        log.tick();
        CHECK(events(log).size() == 2);
        const auto now = AccessLog::Clock::now();
        log.tick(now + 61s);
        auto e = events(log);
        CHECK(e.size() == 3);
        CHECK(e[2] == "login-blocked peer=100.64.0.66 repeated=1999 within=60s");
        log.tick(now + 130s); // A quiet interval ends the counting...
        log.recordRepeating("login-blocked", {{"peer", "100.64.0.66"}, {"retry-after", "9"}}, "retry-after");
        log.recordRepeating("login-blocked", {{"peer", "100.64.0.66"}, {"retry-after", "8"}}, "retry-after");
        log.flushRepeats();
        e = events(log);
        CHECK(e.size() == 5); // ...and the next one is written in full again.
        CHECK(e[3] == "login-blocked peer=100.64.0.66 retry-after=9");
        CHECK(e[4] == "login-blocked peer=100.64.0.66 repeated=1 within=60s");
    }
    {   // Many different sources share one count.
        AccessLog log(file(L"many"));
        for (size_t i = 0; i < AccessLog::kMaxRepeatKeys + 200; ++i)
            log.recordRepeating("login-failed", {{"peer", "100.64.1." + std::to_string(i)}});
        CHECK(events(log).size() == AccessLog::kMaxRepeatKeys + 1);
        log.flushRepeats();
        CHECK(events(log).back() == "login-failed detail=\"from many sources\" repeated=199 within=60s");
    }
    {   // Concurrent writers keep whole lines.
        AccessLog log(file(L"threads"));
        std::vector<std::thread> threads;
        for (int t = 0; t < 8; ++t) threads.emplace_back([&] {
            for (int i = 0; i < 25; ++i) log.record("session-start", {{"id", "x"}, {"peer", "100.64.0.1"}});
        });
        for (auto& t : threads) t.join();
        const auto e = events(log);
        CHECK(e.size() == 200);
        for (const auto& l : e) CHECK(l == "session-start id=x peer=100.64.0.1");
    }
    {   // However a session is closed, its end is recorded.
        AccessLog log(file(L"session"));
        {
            tv::SessionLogEntry entry(log, "0123456789ABCDEF", "100.64.0.9", "laptop.example.ts.net", "1");
            entry.reason = "sign-in ended";
        }
        const auto e = events(log);
        CHECK(e.size() == 2);
        CHECK(e[0] == "session-start id=01234567 peer=100.64.0.9 name=laptop.example.ts.net display=1");
        CHECK(e[1] == "session-end id=01234567 peer=100.64.0.9 name=laptop.example.ts.net seconds=0 reason=\"sign-in ended\"");
    }
    {   // Sign-ins, as the real password check answers them.
        AccessLog log(file(L"auth"));
        auto attempt = [&](tr_auth* auth, const char* path, const std::string& body, const char* session = "") {
            tr_auth_reply out{};
            const int status = tr_auth_route(auth, "100.64.0.9", "POST", path, session, "", body.data(), body.size(), &out);
            tv::host_detail::recordSignIn(&log, path, "100.64.0.9", status, out);
            return out;
        };
        tr_auth* unset = tr_auth_create("");
        attempt(unset, "/api/auth/password", "whatever-1");
        tr_auth_free(unset);
        char record[TR_AUTH_RECORD_CAP]{};
        CHECK(tr_password_hash("correct horse", 13, record));
        tr_auth* auth = tr_auth_create(record);
        for (int i = 0; i < 8; ++i) attempt(auth, "/api/auth/password", "wrong-secret");
        tr_auth_free(auth);
        auth = tr_auth_create(record);
        const auto ok = attempt(auth, "/api/auth/password", "correct horse");
        const auto doc = tv::JsonDoc::parse(ok.json);
        attempt(auth, "/api/auth/logout", "", doc.root().str("session").c_str());
        tr_auth_free(auth);
        const auto e = events(log);
        for (const auto& l : e) std::printf("  %s\n", l.c_str());
        CHECK(e.size() == 5);
        CHECK(e[0] == "login-refused peer=100.64.0.9 reason=\"no password is set on this host\"");
        CHECK(e[1] == "login-failed peer=100.64.0.9");
        CHECK(e[2].starts_with("login-blocked peer=100.64.0.9 retry-after="));
        CHECK(e[3] == "login-ok peer=100.64.0.9");
        CHECK(e[4] == "logout peer=100.64.0.9");
    }
    {   // A reply that never ends is given up on at the deadline, also while it is still
        // sending headers, and an ordinary one is not affected.
        WSADATA wsa;
        CHECK(WSAStartup(MAKEWORD(2, 2), &wsa) == 0);
        SOCKET listener = socket(AF_INET, SOCK_STREAM, 0);
        sockaddr_in addr{};
        addr.sin_family = AF_INET;
        addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
        int len = sizeof(addr);
        CHECK(bind(listener, reinterpret_cast<sockaddr*>(&addr), len) == 0 && listen(listener, 4) == 0);
        CHECK(getsockname(listener, reinterpret_cast<sockaddr*>(&addr), &len) == 0);
        std::thread server([&] {
            const char* starts[] = {"HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n{}", "HTTP/1.1 200 OK\r\n\r\n", "HTTP/1.1 200 OK\r\nX: "};
            for (int i = 0; i < 3; ++i) {
                SOCKET c = accept(listener, nullptr, nullptr);
                char buf[2048];
                recv(c, buf, sizeof(buf), 0);
                send(c, starts[i], int(strlen(starts[i])), 0);
                for (int n = 0; i > 0 && n < 100 && send(c, "x", 1, 0) == 1; ++n) Sleep(100);
                closesocket(c);
            }
        });
        tv::http::RequestOptions opts;
        opts.deadlineMs = 1000;
        for (int i = 0; i < 3; ++i) {
            const auto start = GetTickCount64();
            const auto res = tv::http::requestDirect(L"127.0.0.1", ntohs(addr.sin_port), opts);
            const auto took = GetTickCount64() - start;
            std::printf("  request %d: ok=%d status=%u error=%u %llums\n", i, res.transportOk, res.status, res.winHttpError, took);
            CHECK(res.transportOk == (i == 0));
            CHECK(took < 3000);
            if (i == 0) CHECK(res.status == 200 && res.body == "{}");
        }
        server.join();
        closesocket(listener);
        WSACleanup();
    }
    fs::removeAll(root);
    std::puts("test_access_log: PASS");
    return 0;
}
