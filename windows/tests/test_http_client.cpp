// A request ends at its deadline however slowly the other side answers, and a download leaves
// a file only when all of it has arrived.
#include <winsock2.h>
#include "HttpClient.h"
#include "WinFs.h"
#include <windows.h>
#include <cstdio>
#include <cstdlib>
#include <string>
#include <thread>

#define CHECK(cond)                                                                                \
    do {                                                                                           \
        if (!(cond)) {                                                                             \
            std::fprintf(stderr, "FAIL %s:%d: %s\n", __FILE__, __LINE__, #cond);                   \
            std::exit(1);                                                                          \
        }                                                                                          \
    } while (0)

namespace fs = tv::fs;
namespace http = tv::http;

static bool sendText(SOCKET s, const std::string& text) {
    return send(s, text.data(), static_cast<int>(text.size()), 0) == static_cast<int>(text.size());
}

// Answers one request after another, each in the way its path asks for.
static void serve(SOCKET listener) {
    for (SOCKET c; (c = accept(listener, nullptr, nullptr)) != INVALID_SOCKET; closesocket(c)) {
        char buf[2048];
        const int n = recv(c, buf, sizeof(buf), 0);
        const std::string request(buf, n > 0 ? static_cast<size_t>(n) : 0);
        const auto asked = [&](const char* path) { return request.starts_with(std::string("GET ") + path + " "); };
        if (asked("/ok")) sendText(c, "HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nhello");
        else if (asked("/missing")) sendText(c, "HTTP/1.1 404 Not Found\r\nContent-Length: 4\r\n\r\ngone");
        else if (asked("/moved")) sendText(c, "HTTP/1.1 302 Found\r\nLocation: /ok\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
        else if (asked("/cut")) sendText(c, "HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\nhello");
        else {
            sendText(c, asked("/slow-headers") ? "HTTP/1.1 200 OK\r\nX: " : "HTTP/1.1 200 OK\r\n\r\n");
            for (int i = 0; i < 100 && sendText(c, "x"); ++i) Sleep(100);
        }
    }
}

int main() {
    WSADATA wsa;
    CHECK(WSAStartup(MAKEWORD(2, 2), &wsa) == 0);
    SOCKET listener = socket(AF_INET, SOCK_STREAM, 0);
    sockaddr_in addr{};
    addr.sin_family = AF_INET;
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    int len = sizeof(addr);
    CHECK(bind(listener, reinterpret_cast<sockaddr*>(&addr), len) == 0 && listen(listener, 4) == 0);
    CHECK(getsockname(listener, reinterpret_cast<sockaddr*>(&addr), &len) == 0);
    const uint16_t port = ntohs(addr.sin_port);
    std::thread server(serve, listener);

    const std::wstring base = L"http://127.0.0.1:" + std::to_wstring(port);
    const auto dir = fs::join(fs::tempDirectory(), L"CokacRemote-http-" + std::to_wstring(GetCurrentProcessId()));
    const auto dest = fs::join(dir, L"file.bin");
    fs::removeAll(dir);
    CHECK(fs::createDirectories(dir));

    const auto direct = [&](const wchar_t* path, uint32_t deadlineMs) {
        http::RequestOptions opts;
        opts.path = path;
        opts.deadlineMs = deadlineMs;
        return http::requestDirect(L"127.0.0.1", port, opts);
    };
    std::string body, error;
    const auto get = [&](const wchar_t* path, uint32_t deadlineMs = 10000) {
        body.clear();
        error.clear();
        return http::getString(base + path, body, error, L"test", nullptr, 1024, 2000, 4000, deadlineMs);
    };
    const auto download = [&](const wchar_t* path, uint32_t deadlineMs = 10000, uint64_t maxBytes = 1024,
                              const std::function<void(uint64_t, uint64_t)>& onProgress = nullptr) {
        error.clear();
        return http::downloadFile(base + path, dest, error, L"test", maxBytes, 2000, 4000, onProgress, deadlineMs);
    };
    const auto leftNothing = [&] { return !fs::exists(dest) && !fs::exists(dest + L".part"); };

    const auto ok = direct(L"/ok", 10000);
    CHECK(ok.transportOk && ok.status == 200 && ok.body == "hello");
    CHECK(get(L"/ok") && body == "hello");
    CHECK(get(L"/moved") && body == "hello");
    CHECK(!get(L"/missing") && error == "HTTP 404");

    uint64_t got = 0, expected = 0;
    CHECK(download(L"/ok", 10000, 1024, [&](uint64_t n, uint64_t of) { got = n; expected = of; }));
    CHECK(got == 5 && expected == 5);
    WIN32_FILE_ATTRIBUTE_DATA info{};
    CHECK(GetFileAttributesExW(dest.c_str(), GetFileExInfoStandard, &info) && info.nFileSizeLow == 5);
    CHECK(!fs::exists(dest + L".part"));
    CHECK(!download(L"/missing") && error == "HTTP 404" && leftNothing());
    CHECK(!download(L"/cut") && error == "Download interrupted" && leftNothing());
    CHECK(!download(L"/ok", 10000, 4) && error == "Response exceeds size limit" && leftNothing());

    for (const wchar_t* path : {L"/slow-body", L"/slow-headers"}) {
        const auto inTime = [&](const char* what, const auto& run) {
            const auto start = GetTickCount64();
            const bool answered = run();
            const auto took = GetTickCount64() - start;
            std::printf("  %s %ls: %llums %s\n", what, path, took, error.c_str());
            return !answered && took < 3000;
        };
        CHECK(inTime("request", [&] { return direct(path, 1000).transportOk; }));
        CHECK(inTime("getString", [&] { return get(path, 1000); }));
        CHECK(inTime("downloadFile", [&] { return download(path, 1000); }));
        CHECK(leftNothing());
    }

    closesocket(listener);
    server.join();
    WSACleanup();
    fs::removeAll(dir);
    std::puts("test_http_client: PASS");
    return 0;
}
