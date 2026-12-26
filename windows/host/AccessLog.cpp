#include "AccessLog.h"
#include "SettingsStore.h"
#include "SmallContainers.h"
#include "WinFs.h"
#include <windows.h>
#include <algorithm>
#include <cstdio>
#include <cstdlib>

namespace tv {
namespace {
// Keeps a value on one line: device names come from other machines, so control
// characters, including line breaks, are replaced before they reach the file. `limit`
// counts characters, not bytes.
std::string clean(std::string_view text, size_t limit) {
    std::string out;
    size_t count = 0;
    for (size_t i = 0; i < text.size() && count < limit; ++count) {
        const auto c = static_cast<unsigned char>(text[i]);
        size_t len = c < 0x80 ? 1 : (c >> 5) == 6 ? 2 : (c >> 4) == 14 ? 3 : (c >> 3) == 30 ? 4 : 0;
        bool ok = len != 0 && i + len <= text.size();
        for (size_t k = 1; ok && k < len; ++k)
            ok = (static_cast<unsigned char>(text[i + k]) & 0xC0) == 0x80;
        if (!ok) { out += '?'; ++i; continue; }
        const std::string_view ch = text.substr(i, len);
        i += len;
        const bool control = c < 0x20 || c == 0x7F ||
                             (len == 2 && c == 0xC2 && static_cast<unsigned char>(ch[1]) < 0xA0) ||
                             ch == "\xE2\x80\xA8" || ch == "\xE2\x80\xA9";
        if (control) out += '?';
        else out += ch;
    }
    return out;
}

std::string quoted(std::string value) {
    if (value.find_first_of(" \"=") == std::string::npos) return value;
    for (auto& c : value) if (c == '"') c = '\'';
    return "\"" + value + "\"";
}

std::string timestamp() {
    SYSTEMTIME local{}, utc{};
    FILETIME nowUtc{}, localFt{};
    GetSystemTimeAsFileTime(&nowUtc);
    FileTimeToSystemTime(&nowUtc, &utc);
    if (!SystemTimeToTzSpecificLocalTime(nullptr, &utc, &local)) local = utc;
    // SystemTimeToFileTime keeps the milliseconds, so the difference is the exact offset.
    SystemTimeToFileTime(&local, &localFt);
    FILETIME utcFt{};
    SystemTimeToFileTime(&utc, &utcFt);
    const auto ticks = [](const FILETIME& f) {
        return static_cast<int64_t>((static_cast<uint64_t>(f.dwHighDateTime) << 32) | f.dwLowDateTime);
    };
    const int offset = static_cast<int>((ticks(localFt) - ticks(utcFt)) / 600000000LL);
    char buf[48];
    int n = std::snprintf(buf, sizeof(buf), "%04u-%02u-%02uT%02u:%02u:%02u", local.wYear, local.wMonth, local.wDay,
                          local.wHour, local.wMinute, local.wSecond);
    if (offset == 0) std::snprintf(buf + n, sizeof(buf) - n, "Z");
    else std::snprintf(buf + n, sizeof(buf) - n, "%c%02d:%02d", offset < 0 ? '-' : '+', std::abs(offset) / 60, std::abs(offset) % 60);
    return buf;
}

std::string readAll(const std::wstring& path) {
    HANDLE f = CreateFileW(path.c_str(), GENERIC_READ, FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE, nullptr,
                           OPEN_EXISTING, FILE_ATTRIBUTE_NORMAL | FILE_FLAG_OPEN_REPARSE_POINT, nullptr);
    if (f == INVALID_HANDLE_VALUE) return {};
    std::string out;
    char buf[16384];
    DWORD got = 0;
    while (ReadFile(f, buf, sizeof(buf), &got, nullptr) && got > 0) out.append(buf, got);
    CloseHandle(f);
    return out;
}
} // namespace

AccessLog::AccessLog(std::wstring path, uint64_t maxBytes, std::chrono::milliseconds repeatInterval)
    : path_(std::move(path)), maxBytes_(maxBytes), repeatInterval_(repeatInterval) {}

std::wstring AccessLog::defaultPath() {
    const auto dir = settings::directory();
    return dir.empty() ? std::wstring{} : fs::join(fs::join(dir, L"Logs"), L"access.log");
}

std::string AccessLog::line(std::string_view event, const Fields& fields) {
    std::string out = timestamp() + " " + clean(event, 40);
    for (const auto& f : fields) {
        if (f.value.empty()) continue;
        out += " " + clean(f.key, 24) + "=" + quoted(clean(f.value, 200));
    }
    return out;
}

void AccessLog::record(std::string_view event, const Fields& fields) {
    std::lock_guard lock(mutex_);
    appendLocked(line(event, fields));
}

void AccessLog::recordRepeating(std::string_view event, const Fields& fields, std::string_view ignoring) {
    Repeat next;
    next.event = event;
    next.key = event;
    for (const auto& f : fields) {
        if (!ignoring.empty() && f.key == ignoring) continue;
        next.fields.emplace_back(f.key, f.value);
        next.key += '\x1F';
        next.key += f.key;
        next.key += '=';
        next.key += f.value;
    }
    std::lock_guard lock(mutex_);
    auto find = [&] {
        return std::find_if(repeats_.begin(), repeats_.end(), [&](const Repeat& r) { return r.key == next.key; });
    };
    auto it = find();
    if (it == repeats_.end() && repeats_.size() >= kMaxRepeatKeys) {
        // Too many different ones at once: count the rest together.
        next.key = event;
        next.fields = {{"detail", "from many sources"}};
        it = find();
    }
    if (it != repeats_.end()) {
        ++it->suppressed;
        return;
    }
    next.due = Clock::now() + repeatInterval_;
    repeats_.push_back(std::move(next));
    appendLocked(line(event, fields));
}

void AccessLog::writeCountLocked(Repeat& entry) {
    Fields fields;
    for (const auto& [k, v] : entry.fields) fields.push_back({k, v});
    const auto seconds = (repeatInterval_.count() + 999) / 1000;
    fields.push_back({"repeated", std::to_string(entry.suppressed)});
    fields.push_back({"within", std::to_string(seconds) + "s"});
    appendLocked(line(entry.event, fields));
    entry.suppressed = 0;
}

void AccessLog::tick(Clock::time_point now) {
    std::lock_guard lock(mutex_);
    for (auto it = repeats_.begin(); it != repeats_.end();) {
        if (now < it->due) { ++it; continue; }
        if (it->suppressed == 0) { it = repeats_.erase(it); continue; }
        writeCountLocked(*it);
        it->due = now + repeatInterval_;
        ++it;
    }
}

void AccessLog::flushRepeats() {
    std::lock_guard lock(mutex_);
    for (auto& entry : repeats_) if (entry.suppressed > 0) writeCountLocked(entry);
}

std::vector<std::wstring> AccessLog::archives() const {
    std::vector<std::wstring> names;
    const std::wstring prefix = fs::filename(path_) + L".";
    const auto dir = fs::parentPath(path_);
    fs::forEachDirEntry(dir, [&](const fs::DirEntry& entry) {
        if (entry.isRegularFile() && !entry.isReparsePoint() && entry.name.starts_with(prefix)) names.push_back(entry.name);
        return true;
    });
    // The names end in the time the file was set aside, so they sort by age.
    insertionSort(names.begin(), names.end());
    for (auto& name : names) name = fs::join(dir, name);
    return names;
}

std::wstring AccessLog::newArchivePath() const {
    SYSTEMTIME t{};
    GetLocalTime(&t);
    wchar_t stamp[40];
    swprintf_s(stamp, L".%04u%02u%02u-%02u%02u%02u-%03u", t.wYear, t.wMonth, t.wDay, t.wHour, t.wMinute, t.wSecond, t.wMilliseconds);
    const std::wstring base = path_ + stamp;
    std::wstring candidate = base;
    for (int attempt = 1; fs::exists(candidate); ++attempt) {
        wchar_t suffix[16];
        swprintf_s(suffix, L"-%04d", attempt);
        candidate = base + suffix;
    }
    return candidate;
}

void AccessLog::appendLocked(const std::string& text) {
    if (path_.empty()) return;
    const std::string data = text + "\n";
    fs::createDirectories(fs::parentPath(path_));
    if (fs::isReparsePoint(fs::parentPath(path_)) || fs::isReparsePoint(path_)) return;
    uint64_t size = 0;
    if (fs::fileSize(path_, size) && size > 0 && size + data.size() > maxBytes_) {
        // Set the full file aside. It is never deleted, and never overwrites another.
        MoveFileExW(path_.c_str(), newArchivePath().c_str(), 0);
    }
    HANDLE f = CreateFileW(path_.c_str(), FILE_APPEND_DATA, FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE, nullptr,
                           OPEN_ALWAYS, FILE_ATTRIBUTE_NORMAL | FILE_FLAG_OPEN_REPARSE_POINT, nullptr);
    DWORD written = 0;
    if (f == INVALID_HANDLE_VALUE || !WriteFile(f, data.data(), static_cast<DWORD>(data.size()), &written, nullptr))
        OutputDebugStringW(L"CokacRemote access log: could not write\n");
    if (f != INVALID_HANDLE_VALUE) CloseHandle(f);
}

std::vector<std::string> AccessLog::tail(size_t count) {
    std::vector<std::string> newestFirst;
    if (count == 0 || path_.empty()) return newestFirst;
    std::lock_guard lock(mutex_);
    auto files = archives();
    files.push_back(path_);
    for (auto file = files.rbegin(); file != files.rend() && newestFirst.size() < count; ++file) {
        const std::string text = readAll(*file);
        size_t end = text.size();
        while (end > 0 && newestFirst.size() < count) {
            const size_t nl = text.rfind('\n', end - 1);
            const size_t start = nl == std::string::npos ? 0 : nl + 1;
            if (start < end) newestFirst.push_back(text.substr(start, end - start));
            end = nl == std::string::npos ? 0 : nl;
        }
    }
    return {newestFirst.rbegin(), newestFirst.rend()};
}

SessionLogEntry::SessionLogEntry(AccessLog& log, std::string id, std::string peer, std::string name, const std::string& display)
    : log_(log), id_(id.substr(0, 8)), peer_(std::move(peer)), name_(std::move(name)) {
    log_.record("session-start", {{"id", id_}, {"peer", peer_}, {"name", name_}, {"display", display}});
}

SessionLogEntry::~SessionLogEntry() {
    const auto seconds = std::chrono::duration_cast<std::chrono::seconds>(
        AccessLog::Clock::now() - started_ + std::chrono::milliseconds(500)).count();
    log_.record("session-end", {{"id", id_}, {"peer", peer_}, {"name", name_},
                                {"seconds", std::to_string(seconds)}, {"reason", reason}});
}
} // namespace tv
