#include "ring_spool.hpp"

#include <chrono>
#include <filesystem>
#include <stdexcept>
#include <string>

static void check(bool passed) {
    if (!passed) {
        throw std::runtime_error("Ring spool assertion failed");
    }
}

int main() {
    const auto value = std::chrono::steady_clock::now().time_since_epoch().count();
    const auto directory = std::filesystem::temp_directory_path() / ("is3-ring-spool-" + std::to_string(value));
    try {
        {
            RingSpool buffer(directory, 10);
            check(buffer.empty());
            check(buffer.push("first") == 0);
            check(buffer.push("second") == 1);
            check(buffer.push("last") == 0);
            check(buffer.bytes() == 10);
            bool second_writer_denied = false;
            try {
                RingSpool competing(directory, 10);
            } catch (const std::runtime_error&) {
                second_writer_denied = true;
            }
            check(second_writer_denied);
        }
        const auto interrupted_write = directory / "00000000000000000100.frame.tmp";
        std::ofstream(interrupted_write) << "partial";
        {
            RingSpool recovered(directory, 10);
            check(!std::filesystem::exists(interrupted_write));
            check(recovered.front() == "second");
            recovered.pop();
            check(recovered.front() == "last");
            check(recovered.push("new") == 0);
            recovered.pop();
            check(recovered.front() == "new");
            recovered.pop();
            check(recovered.empty() && recovered.bytes() == 0);
        }
        {
            RingSpool parked(directory, 256);
            parked.push("等待上线");
            parked.push("可投递");
            const auto first = *parked.next_ready(100);
            check(parked.defer(first, 100));
            const auto second = *parked.next_ready(101);
            check(parked.read(second) == "可投递");
            parked.erase(second);
            check(!parked.next_ready(101));
        }
        {
            RingSpool recovered(directory, 256);
            check(!recovered.next_ready(104));
            const auto pending = *recovered.next_ready(105);
            check(recovered.read(pending) == "等待上线");
            recovered.quarantine(pending, 409);
            check(recovered.empty());
            const auto saved = std::filesystem::directory_iterator(directory / "rejected");
            check(saved->path().filename().string().ends_with("-http409.frame"));
        }
    } catch (...) {
        std::filesystem::remove_all(directory);
        throw;
    }
    std::filesystem::remove_all(directory);
}
