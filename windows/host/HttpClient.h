#pragma once
#include <cstdint>
#include <functional>
#include <string>
#include <string_view>

namespace tv::http {

struct ClientResponse;

struct RequestOptions {
    const wchar_t* method = L"GET";
    const wchar_t* path = L"/";
    const wchar_t* headers = nullptr;
    std::string_view body{};
    bool secure = false;
    bool followRedirects = false;
    size_t maxBytes = 2 * 1024 * 1024;
    // Ends the whole exchange after this long however slowly bytes keep arriving; 0 for no
    // limit. The timeouts given to the session only end one that goes quiet.
    uint32_t deadlineMs = 0;
    const wchar_t* responseHeaderName = nullptr;
    std::function<bool()> shouldCancel = nullptr;
    // Takes the reply piece by piece, which then stays out of the response's body. `head` already
    // has the status and the header asked for. Returning false gives up on the reply.
    std::function<bool(const ClientResponse& head, std::string_view piece)> onData = nullptr;
};

struct ClientResponse {
    bool transportOk = false;
    bool truncated = false;
    uint32_t status = 0;
    uint32_t winHttpError = 0;
    std::string body;
    std::wstring responseHeader;
};

class Connection {
public:
    Connection() = default;
    Connection(Connection&& other) noexcept;
    Connection& operator=(Connection&& other) noexcept;
    Connection(const Connection&) = delete;
    Connection& operator=(const Connection&) = delete;
    ~Connection();

    explicit operator bool() const { return conn_ != nullptr; }
    uint32_t lastError() const { return lastError_; }

    ClientResponse send(const RequestOptions& opts) const;

private:
    friend class Session;
    friend Connection connectDirect(const wchar_t* host, uint16_t port,
                                    int resolveTimeoutMs, int connectTimeoutMs,
                                    int sendTimeoutMs, int recvTimeoutMs,
                                    const wchar_t* userAgent);
    void* ownedSession_ = nullptr;
    void* conn_ = nullptr;
    uint32_t lastError_ = 0;
};

class Session {
public:
    Session() = default;
    explicit Session(bool noProxy,
                     int resolveTimeoutMs = 1500,
                     int connectTimeoutMs = 1500,
                     int sendTimeoutMs = 2000,
                     int recvTimeoutMs = 2000,
                     const wchar_t* userAgent = L"CokacRemote");
    Session(Session&& other) noexcept;
    Session& operator=(Session&& other) noexcept;
    Session(const Session&) = delete;
    Session& operator=(const Session&) = delete;
    ~Session();

    explicit operator bool() const { return session_ != nullptr; }
    Connection connect(const wchar_t* host, uint16_t port) const;

private:
    void* session_ = nullptr;
};

Connection connectDirect(const wchar_t* host,
                         uint16_t port,
                         int resolveTimeoutMs = 2000,
                         int connectTimeoutMs = 2000,
                         int sendTimeoutMs = 2000,
                         int recvTimeoutMs = 4000,
                         const wchar_t* userAgent = L"CokacRemote");

ClientResponse requestDirect(const wchar_t* host,
                       uint16_t port,
                       const RequestOptions& opts,
                       int resolveTimeoutMs = 2000,
                       int connectTimeoutMs = 2000,
                       int sendTimeoutMs = 2000,
                       int recvTimeoutMs = 4000,
                       const wchar_t* userAgent = L"CokacRemote");

bool getString(const std::wstring& url,
               std::string& body,
               std::string& error,
               const wchar_t* userAgent = L"CokacRemote/1.0",
               const wchar_t* extraHeaders = L"Accept: application/json\r\nCache-Control: no-cache\r\n",
               size_t maxBytes = 2 * 1024 * 1024,
               int connectTimeoutMs = 10000,
               int recvTimeoutMs = 15000,
               uint32_t deadlineMs = 30000);

bool downloadFile(const std::wstring& url,
                  const std::wstring& dest,
                  std::string& error,
                  const wchar_t* userAgent = L"CokacRemote/1.0",
                  uint64_t maxBytes = 256ULL * 1024ULL * 1024ULL,
                  int connectTimeoutMs = 10000,
                  int recvTimeoutMs = 30000,
                  const std::function<void(uint64_t downloaded, uint64_t total)>& onProgress = nullptr,
                  uint32_t deadlineMs = 5 * 60 * 1000);

} // namespace tv::http
