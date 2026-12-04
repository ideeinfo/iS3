#include "ring_spool.hpp"

#include <curl/curl.h>
#include <mosquitto.h>
#include <nlohmann/json.hpp>

#include <algorithm>
#include <charconv>
#include <chrono>
#include <csignal>
#include <cstdlib>
#include <ctime>
#include <fstream>
#include <iostream>
#include <memory>
#include <map>
#include <mutex>
#include <set>
#include <string_view>
#include <thread>

using Json = nlohmann::json;
using namespace std::chrono_literals;

namespace {

constexpr std::size_t max_frame_bytes = 64 * 1024;
volatile std::sig_atomic_t stopping = 0;
std::mutex spool_mutex;

void stop(int) { stopping = 1; }

std::string env(const char* name, std::string fallback = {}) {
    const auto* value = std::getenv(name);
    return value != nullptr && *value != '\0' ? value : std::move(fallback);
}

int parse_positive(std::string_view text, int maximum) {
    int value = 0;
    auto [ptr, error] = std::from_chars(text.data(), text.data() + text.size(), value);
    if (error != std::errc{} || ptr != text.data() + text.size() || value < 1 || value > maximum) {
        throw std::invalid_argument("Numeric configuration is outside the permitted range");
    }
    return value;
}

std::string real_utc() {
    const auto now = std::time(nullptr);
    std::tm utc{};
    if (gmtime_r(&now, &utc) == nullptr) {
        throw std::runtime_error("Cannot read gateway clock");
    }
    char text[32];
    std::strftime(text, sizeof(text), "%Y-%m-%dT%H:%M:%SZ", &utc);
    return text;
}

const Json& required(const Json& object, std::string_view key) {
    const auto item = object.find(std::string(key));
    if (item == object.end()) {
        throw std::invalid_argument("Missing field in gateway input");
    }
    return *item;
}

std::string input_label(const Json& object, std::string_view key) {
    const auto& field = required(object, key);
    if (!field.is_string()) {
        throw std::invalid_argument("Gateway input field is not a string");
    }
    const auto& value = field.get_ref<const std::string&>();
    if (value.empty() || value.size() > 300) {
        throw std::invalid_argument("Gateway input field is empty or too long");
    }
    return value;
}

struct Gateway {
    std::string project = env("IS3_IOT_PROJECT_ID");
    std::string site = env("IS3_SITE", "fixed");
    std::string id = env("IS3_GATEWAY_ID");

    Json tag(std::string_view input) const {
        if (input.size() > max_frame_bytes) {
            throw std::invalid_argument("Gateway input exceeds 64 KiB");
        }
        const Json envelope = Json::parse(input, nullptr, false);
        if (!envelope.is_object()) {
            throw std::invalid_argument("Gateway input is not a JSON object");
        }
        const Json& body = envelope.contains("case") ? required(envelope, "payload") : envelope;
        if (!body.is_object()) {
            throw std::invalid_argument("Gateway input is not a single telemetry frame");
        }
        const auto& seq = required(body, "seq");
        const auto& payload = required(body, "payload");
        if (!seq.is_number_integer() || seq < 0 || seq > 2'147'483'647 || !payload.is_object()) {
            throw std::invalid_argument("Gateway sequence or payload is invalid");
        }
        return Json{{"project_id", project}, {"site_id", site}, {"gateway_id", id},
                    {"device_code", input_label(body, "deviceId")}, {"channel_code", input_label(body, "channel")},
                    {"seq_no", seq}, {"sampled_at", input_label(body, "sampledAt")},
                    {"received_at", real_utc()}, {"raw_payload", payload}};
    }
};

struct LibraryRuntime {
    LibraryRuntime() {
        if (curl_global_init(CURL_GLOBAL_DEFAULT) != CURLE_OK) {
            throw std::runtime_error("Cannot initialize HTTP transport");
        }
        if (mosquitto_lib_init() != MOSQ_ERR_SUCCESS) {
            curl_global_cleanup();
            throw std::runtime_error("Cannot initialize MQTT transport");
        }
    }
    ~LibraryRuntime() {
        mosquitto_lib_cleanup();
        curl_global_cleanup();
    }
};

std::size_t ignore_reply(char*, std::size_t size, std::size_t count, void*) { return size * count; }

enum class Delivery { completed, rejected, waiting, retry };
struct DeliveryResult { Delivery disposition; int status; };

DeliveryResult deliver(const std::string& url, const std::string& buffered) {
    const auto packet = Json::parse(buffered, nullptr, false);
    if (!packet.is_object() || (packet.contains("frame") && !packet["frame"].is_object())) {
        return {Delivery::rejected, 422};
    }
    // Keep the spool envelope readable by the previous release during a rollback.
    auto frame = packet.contains("frame") ? packet["frame"] : packet;
    if (packet.contains("frame") && packet.contains("mqtt_source")) frame["mqtt_source"] = packet["mqtt_source"];
    const std::string body = frame.dump();
    std::unique_ptr<CURL, decltype(&curl_easy_cleanup)> curl(curl_easy_init(), curl_easy_cleanup);
    std::unique_ptr<curl_slist, decltype(&curl_slist_free_all)> headers(
        curl_slist_append(nullptr, "Content-Type: application/json"), curl_slist_free_all);
    if (!curl || !headers) {
        throw std::runtime_error("Cannot allocate HTTP transport");
    }
    if (packet.contains("mqtt_topic")) {
        if (!packet["mqtt_topic"].is_string()) {
            return {Delivery::rejected, 422};
        }
        const auto& topic = packet["mqtt_topic"].get_ref<const std::string&>();
        if (topic.empty() || topic.size() > 1000 || topic.find_first_of("\r\n") != std::string::npos) {
            return {Delivery::rejected, 422};
        }
        auto* list = curl_slist_append(headers.get(), ("X-Iot-Mqtt-Topic: " + topic).c_str());
        if (list == nullptr) {
            throw std::runtime_error("Cannot allocate MQTT source header");
        }
        headers.release();
        headers.reset(list);
    }
    curl_easy_setopt(curl.get(), CURLOPT_URL, url.c_str());
    curl_easy_setopt(curl.get(), CURLOPT_NOPROXY, "*");
    curl_easy_setopt(curl.get(), CURLOPT_NOSIGNAL, 1L);
    curl_easy_setopt(curl.get(), CURLOPT_CONNECTTIMEOUT_MS, 1000L);
    curl_easy_setopt(curl.get(), CURLOPT_TIMEOUT_MS, 4000L);
    curl_easy_setopt(curl.get(), CURLOPT_POSTFIELDS, body.data());
    curl_easy_setopt(curl.get(), CURLOPT_POSTFIELDSIZE, static_cast<long>(body.size()));
    curl_easy_setopt(curl.get(), CURLOPT_HTTPHEADER, headers.get());
    curl_easy_setopt(curl.get(), CURLOPT_WRITEFUNCTION, ignore_reply);
    if (curl_easy_perform(curl.get()) != CURLE_OK) {
        return {Delivery::retry, 0};
    }
    long code = 0;
    curl_easy_getinfo(curl.get(), CURLINFO_RESPONSE_CODE, &code);
    if (code >= 200 && code < 300) {
        return {Delivery::completed, static_cast<int>(code)};
    }
    if (code == 425) return {Delivery::waiting, 425};
    if (code == 403 || code == 409 || code == 422) return {Delivery::rejected, static_cast<int>(code)};
    return {Delivery::retry, static_cast<int>(code)};
}

bool drain(RingSpool& spool, const std::string& endpoint, std::size_t limit,
           std::chrono::steady_clock::time_point deadline = std::chrono::steady_clock::time_point::max()) {
    while (limit-- > 0 && std::chrono::steady_clock::now() < deadline) {
        std::unique_lock lock(spool_mutex);
        if (spool.empty()) return true;
        const auto now = std::time(nullptr);
        const auto id = spool.next_ready(now);
        if (!id) return false;
        const auto message = spool.read(*id);
        lock.unlock();
        const auto result = deliver(endpoint, message);
        lock.lock();
        if (!spool.contains(*id)) continue;
        switch (result.disposition) {
        case Delivery::retry:
            return false;
        case Delivery::waiting:
            if (spool.defer(*id, now)) break;
            [[fallthrough]];
        case Delivery::rejected:
            spool.quarantine(*id, result.status);
            std::cerr << "报文已转入本机隔离目录，HTTP " << result.status << "\n";
            break;
        case Delivery::completed:
            spool.erase(*id);
            break;
        }
    }
    return true;
}

void enqueue(RingSpool& spool, const std::string& contents) {
    std::lock_guard lock(spool_mutex);
    const auto evicted = spool.push(contents);
    if (evicted > 0) {
        std::cerr << "Offline buffer filled; evicted " << evicted << " oldest telemetry frame(s).\n";
    }
}

#include "mqtt_listeners.hpp"

void replay(std::istream& input, const Gateway& gateway, bool print, RingSpool* spool,
            const std::string& endpoint) {
    for (std::string line; !stopping && std::getline(input, line);) {
        if (line.empty()) {
            continue;
        }
        const auto frame = gateway.tag(line).dump();
        if (print) {
            std::cout << frame << '\n';
        } else {
            enqueue(*spool, frame);
        }
    }
    if (spool != nullptr) {
        drain(*spool, endpoint, std::numeric_limits<std::size_t>::max());
        if (!spool->empty()) {
            std::cerr << "Platform unavailable; " << spool->bytes() << " telemetry bytes remain buffered.\n";
        }
    }
}

}  // namespace

int main(int argc, char** argv) {
    try {
        std::signal(SIGINT, stop);
        std::signal(SIGTERM, stop);
        const Gateway gateway;
        if (gateway.project.empty() || gateway.id.empty()) {
            throw std::invalid_argument("Set IS3_IOT_PROJECT_ID and IS3_GATEWAY_ID for this station");
        }
        if (gateway.site != "fixed" && gateway.site != "vehicle") {
            throw std::invalid_argument("IS3_SITE must be fixed or vehicle");
        }
        const std::string mode = argc > 1 ? argv[1] : "--mqtt";
        if (argc > 3 || (mode != "--mqtt" && mode != "--replay" && mode != "--print-frames")
            || (mode == "--mqtt" && argc > 2)) {
            throw std::invalid_argument("Use --mqtt, --replay [file], or --print-frames [file]");
        }
        std::string endpoint = env("PY_CONTROL_URL", "http://127.0.0.1:28382/internal/v1");
        if (!endpoint.starts_with("http://") && !endpoint.starts_with("https://")) {
            throw std::invalid_argument("PY_CONTROL_URL must be an HTTP(S) endpoint");
        }
        if (endpoint.ends_with('/')) {
            endpoint.pop_back();
        }
        endpoint += "/frames";
        if (mode == "--print-frames") {
            std::ifstream file(argc == 3 ? argv[2] : "");
            if (argc == 3 && !file.is_open()) {
                throw std::runtime_error("Cannot open the replay file");
            }
            replay(argc == 3 ? file : std::cin, gateway, true, nullptr, endpoint);
            return EXIT_SUCCESS;
        }

        const LibraryRuntime libraries;
        RingSpool spool(env("IS3_GATEWAY_SPOOL", "./iot-spool"),
            static_cast<std::uintmax_t>(parse_positive(env("RING_BUFFER_MB", "128"), 128)) * 1024 * 1024);
        if (mode == "--replay") {
            std::ifstream file(argc == 3 ? argv[2] : "");
            if (argc == 3 && !file.is_open()) {
                throw std::runtime_error("Cannot open the replay file");
            }
            replay(argc == 3 ? file : std::cin, gateway, false, &spool, endpoint);
        } else {
            const auto directory = env("IS3_MQTT_CONTROL_DIR");
            if (directory.empty()) throw std::invalid_argument("Set the station MQTT control directory");
            listen(gateway, spool, directory, endpoint);
        }
        return EXIT_SUCCESS;
    } catch (const std::exception&) {
        std::cerr << "Gateway configuration, input, or buffer failed. Check the selected mode and local data paths.\n";
        return EXIT_FAILURE;
    }
}
