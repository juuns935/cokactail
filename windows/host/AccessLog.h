#pragma once
#include <chrono>
#include <cstddef>
#include <cstdint>
#include <initializer_list>
#include <memory>
#include <mutex>
#include <string>
#include <string_view>
#include <vector>

namespace tv {

// An append-only record of who reached this host and when: sign-ins that worked or
// failed, remote sessions starting and ending, and password changes. The Windows
// counterpart of macos/Sources/CokacRemote/AccessLog.swift, with the same line format:
//
//     2026-12-19T21:30:05+09:00 login-ok peer=100.64.0.9
//
// It never holds a password, a session token, anything typed or shown, or a file name.
// Nothing in it is ever deleted: when the file passes `maxBytes` it is set aside under a
// name that carries the time (`access.log.20261220-213005-123`) and a new one is started.
//
// Events that someone can cause at will without signing in go through recordRepeating(),
// which writes the first at once and then at most one line per interval with a count, so
// that they cannot grow the log without limit.
class AccessLog {
public:
    using Clock = std::chrono::steady_clock;
    struct Field { std::string_view key; std::string value; };
    using Fields = std::vector<Field>;

    // How many different repeated events are counted separately. Past this they share one
    // count, so that many callers cannot each claim a line per interval.
    static constexpr size_t kMaxRepeatKeys = 64;

    explicit AccessLog(std::wstring path, uint64_t maxBytes = 1048576,
                       std::chrono::milliseconds repeatInterval = std::chrono::seconds(60));

    // %ProgramData%\CokacRemote\Logs\access.log, next to the settings and as private as
    // they are. The host may run as the user or as the service, so it is not per user.
    static std::wstring defaultPath();

    const std::wstring& path() const { return path_; }

    // Fields with an empty value are left out.
    void record(std::string_view event, const Fields& fields = {});
    // `ignoring` names a field that is written but does not make an event a different one.
    void recordRepeating(std::string_view event, const Fields& fields, std::string_view ignoring = {});
    // Writes the counts whose interval has passed. Call about once a second.
    void tick(Clock::time_point now = Clock::now());
    // Writes the counts still being collected. Call before the process ends.
    void flushRepeats();
    // The newest `count` lines, oldest first, read back through the files set aside.
    std::vector<std::string> tail(size_t count);

    static std::string line(std::string_view event, const Fields& fields);

private:
    struct Repeat {
        std::string key, event;
        std::vector<std::pair<std::string, std::string>> fields;
        uint64_t suppressed = 0;
        Clock::time_point due;
    };
    void appendLocked(const std::string& line);
    void writeCountLocked(Repeat& entry);
    std::vector<std::wstring> archives() const;
    std::wstring newArchivePath() const;

    std::wstring path_;
    uint64_t maxBytes_;
    std::chrono::milliseconds repeatInterval_;
    std::mutex mutex_;
    std::vector<Repeat> repeats_;
};

// Writes "session-start" when made and "session-end", with the length and the reason if
// one was set, when destroyed, so that no way of closing a session can miss the log.
class SessionLogEntry {
public:
    SessionLogEntry(AccessLog& log, std::string id, std::string peer, std::string name, const std::string& display);
    ~SessionLogEntry();
    SessionLogEntry(const SessionLogEntry&) = delete;
    SessionLogEntry& operator=(const SessionLogEntry&) = delete;
    std::string reason;

private:
    AccessLog& log_;
    std::string id_, peer_, name_;
    AccessLog::Clock::time_point started_ = AccessLog::Clock::now();
};

} // namespace tv
