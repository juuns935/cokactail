#include "HttpClient.h"
#include "WinFs.h"
#include <windows.h>
#include <winhttp.h>

namespace tv::http {
namespace {

struct CrackedUrl {
    std::wstring host;
    std::wstring pathAndQuery;
    INTERNET_PORT port = INTERNET_DEFAULT_HTTPS_PORT;
    bool secure = true;
    bool ok = false;
};

CrackedUrl crackUrl(const std::wstring& url) {
    CrackedUrl out;
    URL_COMPONENTSW uc{};
    uc.dwStructSize = sizeof(uc);
    wchar_t hostBuf[512]{};
    wchar_t pathBuf[2048]{};
    wchar_t extraBuf[1024]{};
    uc.lpszHostName = hostBuf;
    uc.dwHostNameLength = ARRAYSIZE(hostBuf);
    uc.lpszUrlPath = pathBuf;
    uc.dwUrlPathLength = ARRAYSIZE(pathBuf);
    uc.lpszExtraInfo = extraBuf;
    uc.dwExtraInfoLength = ARRAYSIZE(extraBuf);
    if (!WinHttpCrackUrl(url.c_str(), 0, 0, &uc)) return out;
    if (uc.nScheme != INTERNET_SCHEME_HTTPS && uc.nScheme != INTERNET_SCHEME_HTTP) return out;
    out.host.assign(uc.lpszHostName, uc.dwHostNameLength);
    out.pathAndQuery.assign(uc.lpszUrlPath, uc.dwUrlPathLength);
    if (uc.dwExtraInfoLength > 0) out.pathAndQuery.append(uc.lpszExtraInfo, uc.dwExtraInfoLength);
    if (out.pathAndQuery.empty()) out.pathAndQuery = L"/";
    out.port = uc.nPort;
    out.secure = (uc.nScheme == INTERNET_SCHEME_HTTPS);
    out.ok = !out.host.empty();
    return out;
}

HINTERNET openSession(const wchar_t* userAgent) {
    HINTERNET h = WinHttpOpen(userAgent, WINHTTP_ACCESS_TYPE_AUTOMATIC_PROXY,
                              WINHTTP_NO_PROXY_NAME, WINHTTP_NO_PROXY_BYPASS, WINHTTP_FLAG_ASYNC);
    if (!h) {
        h = WinHttpOpen(userAgent, WINHTTP_ACCESS_TYPE_DEFAULT_PROXY,
                        WINHTTP_NO_PROXY_NAME, WINHTTP_NO_PROXY_BYPASS, WINHTTP_FLAG_ASYNC);
    }
    return h;
}

// One request of an asynchronous session, waited for step by step. Only in that mode does
// WinHTTP let a request be closed, and so ended, while a step is under way.
class Exchange {
public:
    explicit Exchange(HINTERNET request) : request_(request) {
        if (!request_) { error_ = GetLastError(); return; }
        done_ = CreateEventW(nullptr, FALSE, FALSE, nullptr);
        closed_ = CreateEventW(nullptr, TRUE, FALSE, nullptr);
        DWORD_PTR self = context();
        watched_ = done_ && closed_ &&
                   WinHttpSetOption(request_, WINHTTP_OPTION_CONTEXT_VALUE, &self, sizeof(self)) &&
                   WinHttpSetStatusCallback(request_, onStatus,
                                            WINHTTP_CALLBACK_FLAG_ALL_COMPLETIONS | WINHTTP_CALLBACK_FLAG_HANDLES,
                                            0) != WINHTTP_INVALID_STATUS_CALLBACK;
        if (!watched_) error_ = GetLastError();
    }
    // WinHTTP may use this object and the read buffer until it reports the handle closed.
    ~Exchange() {
        if (request_) WinHttpCloseHandle(request_);
        if (watched_) WaitForSingleObject(closed_, INFINITE);
        if (done_) CloseHandle(done_);
        if (closed_) CloseHandle(closed_);
    }
    Exchange(const Exchange&) = delete;
    Exchange& operator=(const Exchange&) = delete;

    explicit operator bool() const { return watched_; }
    HINTERNET get() const { return request_; }
    DWORD_PTR context() const { return reinterpret_cast<DWORD_PTR>(this); }
    DWORD error() const { return error_; }
    DWORD bytesRead() const { return bytesRead_; }

    // Waits for the step whose call returned `started`; `deadline` is a tick count, 0 for none.
    bool finish(BOOL started, uint64_t deadline) {
        if (!started) { error_ = GetLastError(); return false; }
        const uint64_t now = GetTickCount64();
        const DWORD wait = !deadline ? INFINITE : now < deadline ? static_cast<DWORD>(deadline - now) : 0;
        error_ = WaitForSingleObject(done_, wait) == WAIT_OBJECT_0 ? failure_ : ERROR_WINHTTP_TIMEOUT;
        return error_ == 0;
    }

private:
    static void CALLBACK onStatus(HINTERNET, DWORD_PTR context, DWORD status, LPVOID info, DWORD length) {
        auto* self = reinterpret_cast<Exchange*>(context);
        if (!self) return;
        switch (status) {
        case WINHTTP_CALLBACK_STATUS_HANDLE_CLOSING:
            SetEvent(self->closed_);
            return;
        case WINHTTP_CALLBACK_STATUS_READ_COMPLETE:
            self->bytesRead_ = length;
            break;
        case WINHTTP_CALLBACK_STATUS_REQUEST_ERROR:
            self->failure_ = static_cast<WINHTTP_ASYNC_RESULT*>(info)->dwError;
            break;
        case WINHTTP_CALLBACK_STATUS_SENDREQUEST_COMPLETE:
        case WINHTTP_CALLBACK_STATUS_HEADERS_AVAILABLE:
            break;
        default:
            return;
        }
        SetEvent(self->done_);
    }

    HINTERNET request_ = nullptr;
    HANDLE done_ = nullptr, closed_ = nullptr;
    bool watched_ = false;
    DWORD error_ = 0, failure_ = 0, bytesRead_ = 0;
};

// Gets a whole reply with status 200, also from where it redirects to.
bool get(const std::wstring& url, RequestOptions opts, const wchar_t* userAgent,
         int connectTimeoutMs, int recvTimeoutMs, ClientResponse& res, std::string& error) {
    const auto u = crackUrl(url);
    if (!u.ok) {
        error = "Invalid URL";
        return false;
    }
    opts.path = u.pathAndQuery.c_str();
    opts.secure = u.secure;
    opts.followRedirects = true;
    const Session session(false, connectTimeoutMs, connectTimeoutMs, connectTimeoutMs, recvTimeoutMs, userAgent);
    res = session.connect(u.host.c_str(), u.port).send(opts);
    if (res.status != 0 && res.status != 200) {
        error = "HTTP " + std::to_string(res.status);
        return false;
    }
    if (!res.transportOk) {
        error = "Network request failed (error " + std::to_string(res.winHttpError) + ")";
        return false;
    }
    if (res.truncated) {
        error = "Response exceeds size limit";
        return false;
    }
    return true;
}

} // namespace

Connection::Connection(Connection&& other) noexcept
    : ownedSession_(other.ownedSession_), conn_(other.conn_), lastError_(other.lastError_) {
    other.ownedSession_ = nullptr;
    other.conn_ = nullptr;
    other.lastError_ = 0;
}

Connection& Connection::operator=(Connection&& other) noexcept {
    if (this != &other) {
        if (conn_) WinHttpCloseHandle(conn_);
        if (ownedSession_) WinHttpCloseHandle(ownedSession_);
        ownedSession_ = other.ownedSession_;
        conn_ = other.conn_;
        lastError_ = other.lastError_;
        other.ownedSession_ = nullptr;
        other.conn_ = nullptr;
        other.lastError_ = 0;
    }
    return *this;
}

Connection::~Connection() {
    if (conn_) WinHttpCloseHandle(conn_);
    if (ownedSession_) WinHttpCloseHandle(ownedSession_);
}

ClientResponse Connection::send(const RequestOptions& opts) const {
    ClientResponse res;
    if (!conn_) {
        res.winHttpError = lastError_;
        return res;
    }
    DWORD flags = opts.secure ? WINHTTP_FLAG_SECURE : 0;
    const uint64_t deadline = opts.deadlineMs ? GetTickCount64() + opts.deadlineMs : 0;
    char buf[8192]; // before `req`, which waits until WinHTTP is done with it
    Exchange req(WinHttpOpenRequest(conn_, opts.method, opts.path, nullptr,
                                    WINHTTP_NO_REFERER, WINHTTP_DEFAULT_ACCEPT_TYPES, flags));
    if (!req) {
        res.winHttpError = req.error();
        return res;
    }
    DWORD redirects = opts.followRedirects ? WINHTTP_OPTION_REDIRECT_POLICY_DISALLOW_HTTPS_TO_HTTP
                                           : WINHTTP_OPTION_REDIRECT_POLICY_NEVER;
    if (!WinHttpSetOption(req.get(), WINHTTP_OPTION_REDIRECT_POLICY, &redirects, sizeof(redirects))) {
        res.winHttpError = GetLastError();
        return res;
    }
    const DWORD bodyLen = static_cast<DWORD>(opts.body.size());
    void* bodyPtr = bodyLen > 0 ? const_cast<char*>(opts.body.data()) : WINHTTP_NO_REQUEST_DATA;
    const wchar_t* hdrs = (opts.headers && opts.headers[0]) ? opts.headers : WINHTTP_NO_ADDITIONAL_HEADERS;
    const DWORD hdrLen = (opts.headers && opts.headers[0]) ? DWORD(-1) : 0;
    if (!req.finish(WinHttpSendRequest(req.get(), hdrs, hdrLen, bodyPtr, bodyLen, bodyLen, req.context()), deadline) ||
        !req.finish(WinHttpReceiveResponse(req.get(), nullptr), deadline)) {
        res.winHttpError = req.error();
        return res;
    }
    DWORD status = 0, sz = sizeof(status);
    if (!WinHttpQueryHeaders(req.get(), WINHTTP_QUERY_STATUS_CODE | WINHTTP_QUERY_FLAG_NUMBER,
                             WINHTTP_HEADER_NAME_BY_INDEX, &status, &sz, WINHTTP_NO_HEADER_INDEX)) {
        res.winHttpError = GetLastError();
        return res;
    }
    res.status = status;
    if (opts.responseHeaderName && opts.responseHeaderName[0]) {
        wchar_t hdrBuf[256]{};
        DWORD hdrBytes = sizeof(hdrBuf);
        if (WinHttpQueryHeaders(req.get(), WINHTTP_QUERY_CUSTOM, opts.responseHeaderName,
                                hdrBuf, &hdrBytes, WINHTTP_NO_HEADER_INDEX)) {
            res.responseHeader = hdrBuf;
        }
    }
    uint64_t received = 0;
    for (;;) {
        if (opts.shouldCancel && opts.shouldCancel()) {
            return res;
        }
        if (!req.finish(WinHttpReadData(req.get(), buf, sizeof(buf), nullptr), deadline)) {
            res.winHttpError = req.error();
            return res;
        }
        const DWORD count = req.bytesRead();
        if (count == 0) break;
        received += count;
        if (received > opts.maxBytes) {
            res.truncated = true;
            res.transportOk = true;
            return res;
        }
        if (!opts.onData) {
            res.body.append(buf, count);
        } else if (!opts.onData(res, {buf, count})) {
            res.winHttpError = ERROR_CANCELLED;
            return res;
        }
    }
    res.transportOk = true;
    return res;
}

Session::Session(bool noProxy,
                 int resolveTimeoutMs,
                 int connectTimeoutMs,
                 int sendTimeoutMs,
                 int recvTimeoutMs,
                 const wchar_t* userAgent) {
    if (noProxy) {
        session_ = WinHttpOpen(userAgent, WINHTTP_ACCESS_TYPE_NO_PROXY, nullptr, nullptr, WINHTTP_FLAG_ASYNC);
    } else {
        session_ = openSession(userAgent);
    }
    if (session_) {
        WinHttpSetTimeouts(session_, resolveTimeoutMs, connectTimeoutMs, sendTimeoutMs, recvTimeoutMs);
    }
}

Session::Session(Session&& other) noexcept : session_(other.session_) {
    other.session_ = nullptr;
}

Session& Session::operator=(Session&& other) noexcept {
    if (this != &other) {
        if (session_) WinHttpCloseHandle(session_);
        session_ = other.session_;
        other.session_ = nullptr;
    }
    return *this;
}

Session::~Session() {
    if (session_) WinHttpCloseHandle(session_);
}

Connection Session::connect(const wchar_t* host, uint16_t port) const {
    Connection c;
    if (!session_) return c;
    c.conn_ = WinHttpConnect(session_, host, port, 0);
    if (!c.conn_) c.lastError_ = GetLastError();
    return c;
}

Connection connectDirect(const wchar_t* host,
                         uint16_t port,
                         int resolveTimeoutMs,
                         int connectTimeoutMs,
                         int sendTimeoutMs,
                         int recvTimeoutMs,
                         const wchar_t* userAgent) {
    Connection c;
    HINTERNET s = WinHttpOpen(userAgent, WINHTTP_ACCESS_TYPE_NO_PROXY, nullptr, nullptr, WINHTTP_FLAG_ASYNC);
    if (!s) {
        c.lastError_ = GetLastError();
        return c;
    }
    WinHttpSetTimeouts(s, resolveTimeoutMs, connectTimeoutMs, sendTimeoutMs, recvTimeoutMs);
    HINTERNET conn = WinHttpConnect(s, host, port, 0);
    if (!conn) {
        c.lastError_ = GetLastError();
        WinHttpCloseHandle(s);
        return c;
    }
    c.ownedSession_ = s;
    c.conn_ = conn;
    return c;
}

ClientResponse requestDirect(const wchar_t* host,
                       uint16_t port,
                       const RequestOptions& opts,
                       int resolveTimeoutMs,
                       int connectTimeoutMs,
                       int sendTimeoutMs,
                       int recvTimeoutMs,
                       const wchar_t* userAgent) {
    auto conn = connectDirect(host, port, resolveTimeoutMs, connectTimeoutMs,
                              sendTimeoutMs, recvTimeoutMs, userAgent);
    return conn.send(opts);
}

bool getString(const std::wstring& url,
               std::string& body,
               std::string& error,
               const wchar_t* userAgent,
               const wchar_t* extraHeaders,
               size_t maxBytes,
               int connectTimeoutMs,
               int recvTimeoutMs,
               uint32_t deadlineMs) {
    RequestOptions opts;
    opts.headers = extraHeaders;
    opts.maxBytes = maxBytes;
    opts.deadlineMs = deadlineMs;
    ClientResponse res;
    if (!get(url, std::move(opts), userAgent, connectTimeoutMs, recvTimeoutMs, res, error)) return false;
    body = std::move(res.body);
    return true;
}

bool downloadFile(const std::wstring& url,
                  const std::wstring& dest,
                  std::string& error,
                  const wchar_t* userAgent,
                  uint64_t maxBytes,
                  int connectTimeoutMs,
                  int recvTimeoutMs,
                  const std::function<void(uint64_t downloaded, uint64_t total)>& onProgress,
                  uint32_t deadlineMs) {
    const std::wstring part = dest + L".part";
    tv::fs::removePath(part);
    tv::fs::removePath(dest);
    HANDLE f = CreateFileW(part.c_str(), GENERIC_WRITE, 0, nullptr, CREATE_ALWAYS, FILE_ATTRIBUTE_NORMAL, nullptr);
    if (f == INVALID_HANDLE_VALUE) {
        error = "Could not create temporary file";
        return false;
    }
    uint64_t total = 0;
    bool written = true;
    RequestOptions opts;
    opts.maxBytes = static_cast<size_t>(maxBytes);
    opts.deadlineMs = deadlineMs;
    opts.responseHeaderName = L"Content-Length";
    opts.onData = [&](const ClientResponse& head, std::string_view piece) {
        if (head.status != 200) return false;
        DWORD count = 0;
        written = WriteFile(f, piece.data(), static_cast<DWORD>(piece.size()), &count, nullptr) && count == piece.size();
        if (!written) return false;
        total += piece.size();
        if (onProgress) onProgress(total, _wcstoui64(head.responseHeader.c_str(), nullptr, 10));
        return true;
    };
    ClientResponse res;
    bool ok = get(url, std::move(opts), userAgent, connectTimeoutMs, recvTimeoutMs, res, error);
    CloseHandle(f);
    const uint64_t expected = _wcstoui64(res.responseHeader.c_str(), nullptr, 10);
    if (!written) {
        error = "Disk write failed";
    } else if (ok && expected && total != expected) {
        error = "Download interrupted"; // WinHTTP takes a reply that was cut short for a finished one.
        ok = false;
    } else if (ok && total == 0) {
        error = "Downloaded file is empty";
        ok = false;
    } else if (ok && !MoveFileExW(part.c_str(), dest.c_str(), MOVEFILE_REPLACE_EXISTING)) {
        error = "Could not finalize downloaded file";
        ok = false;
    }
    if (!ok) tv::fs::removePath(part);
    return ok;
}

} // namespace tv::http
