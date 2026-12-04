#pragma once

#include <algorithm>
#include <cstdint>
#include <ctime>
#include <chrono>
#include <optional>
#include <vector>
#include <filesystem>
#include <fstream>
#include <iomanip>
#include <limits>
#include <map>
#include <sstream>
#include <stdexcept>
#include <string>
#include <utility>

#include <fcntl.h>
#include <sys/file.h>
#include <unistd.h>

// Keeps frame order across process restarts and evicts oldest frames at the byte limit.
class RingSpool {
public:
    RingSpool(std::filesystem::path directory, std::uintmax_t max_bytes)
        : directory_(std::move(directory)), lock_(directory_), max_bytes_(max_bytes) {
        for (const auto& file : std::filesystem::directory_iterator(directory_)) {
            if (!file.is_regular_file() || file.is_symlink()) {
                continue;
            }
            const auto filename = file.path().filename().string();
            if (filename.size() >= 32 && numeric_id(filename.substr(0, 20))) {
                const auto suffix = filename.substr(20);
                const auto frame = directory_ / (filename.substr(0, 20) + ".frame");
                if (suffix == ".frame.retry.tmp" || (suffix == ".frame.retry" && !std::filesystem::exists(frame))) {
                    std::filesystem::remove(file.path());
                    continue;
                }
            }
            if (filename.size() == 30 && filename.ends_with(".frame.tmp") && numeric_id(filename.substr(0, 20))) {
                std::filesystem::remove(file.path());
                continue;
            }
            const auto stem = file.path().stem().string();
            if (file.path().extension() != ".frame" || !numeric_id(stem)) {
                continue;
            }
            const auto id = static_cast<std::uint64_t>(std::stoull(stem));
            if (id == std::numeric_limits<std::uint64_t>::max()) {
                throw std::runtime_error("Frame sequence exhausted");
            }
            const auto size = file.file_size();
            frames_.emplace(id, size);
            std::ifstream marker(retry_path(id));
            Retry retry{};
            if (marker >> retry.after >> retry.attempts) retries_[id] = retry;
            bytes_ += size;
            if (id >= next_id_) {
                next_id_ = id + 1;
            }
        }
        evict_until(max_bytes_);
    }

    std::size_t push(const std::string& frame) {
        if (frame.empty() || frame.size() > max_bytes_ || next_id_ == std::numeric_limits<std::uint64_t>::max()) {
            throw std::runtime_error("Frame is empty, too large, or its sequence is exhausted");
        }
        const auto destination = frame_path(next_id_);
        const auto temporary = destination.string() + ".tmp";
        {
            std::ofstream stream(temporary, std::ios::binary | std::ios::trunc);
            stream.exceptions(std::ios::badbit | std::ios::failbit);
            stream << frame;
            stream.close();
        }
        const auto removed = evict_until(max_bytes_ - frame.size());
        std::filesystem::rename(temporary, destination);
        frames_.emplace(next_id_, frame.size());
        bytes_ += frame.size();
        ++next_id_;
        return removed;
    }

    bool empty() const noexcept { return frames_.empty(); }
    bool contains(std::uint64_t id) const noexcept { return frames_.contains(id); }
    std::uintmax_t bytes() const noexcept { return bytes_; }

    std::optional<std::uint64_t> next_ready(std::time_t now) const {
        for (const auto& [id, size] : frames_) {
            auto retry = retries_.find(id);
            if (retry == retries_.end() || retry->second.after <= now) return id;
        }
        return std::nullopt;
    }

    std::string read(std::uint64_t id) const {
        std::ifstream stream(frame_path(id), std::ios::binary);
        stream.exceptions(std::ios::badbit | std::ios::failbit);
        std::string data(frames_.at(id), '\0');
        stream.read(data.data(), static_cast<std::streamsize>(data.size()));
        return data;
    }

    std::string front() const { return read(frames_.begin()->first); }

    void erase(std::uint64_t id) {
        if (!std::filesystem::remove(frame_path(id))) throw std::runtime_error("待确认的缓存帧缺失");
        forget(id);
    }
    void pop() { erase(frames_.begin()->first); }

    bool defer(std::uint64_t id, std::time_t now) {
        const auto attempt = retries_[id].attempts + 1;
        if (attempt > 64) return false;
        const auto deadline = now + std::min(300, 5 << std::min(6U, attempt - 1));
        const auto path = retry_path(id);
        {
            std::ofstream file(path.string() + ".tmp");
            file.exceptions(std::ios::failbit | std::ios::badbit);
            file << deadline << " " << attempt;
            file.close();
        }
        std::filesystem::rename(path.string() + ".tmp", path);
        retries_[id] = {deadline, attempt};
        return true;
    }

    void quarantine(std::uint64_t id, int status) {
        const auto folder = directory_ / "rejected";
        std::filesystem::create_directories(folder);
        const auto timestamp = std::chrono::system_clock::now().time_since_epoch().count();
        const auto file = folder / (std::to_string(timestamp) + "-" + frame_path(id).stem().string()
            + "-http" + std::to_string(status) + ".frame");
        std::filesystem::rename(frame_path(id), file);
        forget(id);
        std::vector<std::filesystem::path> retained;
        std::uintmax_t bytes = 0;
        for (const auto& item : std::filesystem::directory_iterator(folder)) {
            if (!item.is_regular_file() || item.is_symlink() || item.path().extension() != ".frame") continue;
            retained.push_back(item.path());
            bytes += item.file_size();
        }
        std::sort(retained.begin(), retained.end());
        for (std::size_t i = 0; i < retained.size() && (retained.size() - i > 512
            || bytes > std::max<std::uintmax_t>(65536, max_bytes_ / 8)); ++i) {
            const auto size = std::filesystem::file_size(retained[i]);
            std::filesystem::remove(retained[i]);
            bytes -= size;
        }
    }

private:
    struct Retry { std::time_t after; unsigned attempts; };
    std::map<std::uint64_t, Retry> retries_;
    std::filesystem::path retry_path(std::uint64_t id) const { return frame_path(id).string() + ".retry"; }

    void forget(std::uint64_t id) {
        bytes_ -= frames_.at(id);
        frames_.erase(id);
        retries_.erase(id);
        std::filesystem::remove(retry_path(id));
    }

    class DirectoryLock {
    public:
        explicit DirectoryLock(const std::filesystem::path& path) {
            std::filesystem::create_directories(path);
            file_ = ::open((path / ".lock").c_str(), O_CREAT | O_NOFOLLOW | O_CLOEXEC | O_RDWR, 0600);
            if (file_ < 0) {
                throw std::runtime_error("Cannot open the offline buffer lock");
            }
            if (::flock(file_, LOCK_EX | LOCK_NB) != 0) {
                ::close(file_);
                throw std::runtime_error("Offline buffer is already held by another gateway");
            }
        }
        ~DirectoryLock() { ::close(file_); }
        DirectoryLock(const DirectoryLock&) = delete;
        DirectoryLock& operator=(const DirectoryLock&) = delete;
    private:
        int file_;
    };

    static bool numeric_id(const std::string& stem) {
        return stem.size() == 20 && stem.find_first_not_of("0123456789") == std::string::npos;
    }

    std::size_t evict_until(std::uintmax_t limit) {
        std::size_t removed = 0;
        while (bytes_ > limit) {
            pop();
            ++removed;
        }
        return removed;
    }

    std::filesystem::path frame_path(std::uint64_t id) const {
        std::ostringstream filename;
        filename << std::setfill('0') << std::setw(20) << id << ".frame";
        return directory_ / filename.str();
    }

    std::filesystem::path directory_;
    DirectoryLock lock_;
    std::uintmax_t max_bytes_;
    std::uintmax_t bytes_ = 0;
    std::uint64_t next_id_ = 0;
    std::map<std::uint64_t, std::uintmax_t> frames_;
};
