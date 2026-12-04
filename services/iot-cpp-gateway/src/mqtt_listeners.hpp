// The private station control volume carries only subscription specifications and receipts.
using Broker = std::pair<std::string, int>;
using Filters = std::set<std::string>;

class BrokerListener {
public:
    BrokerListener(Broker address, Filters filters, const Gateway& gateway, RingSpool& spool)
        : address_(std::move(address)), filters_(std::move(filters)), gateway_(gateway), spool_(spool),
          client_(mosquitto_new(nullptr, true, this), mosquitto_destroy) {
        if (!client_) throw std::runtime_error("Cannot allocate MQTT listener");
        mosquitto_connect_callback_set(client_.get(), connected);
        mosquitto_disconnect_callback_set(client_.get(), disconnected);
        mosquitto_subscribe_callback_set(client_.get(), subscribed);
        mosquitto_message_callback_set(client_.get(), received);
        mosquitto_reconnect_delay_set(client_.get(), 1, 10, true);
    }

    ~BrokerListener() {
        if (started_) {
            mosquitto_disconnect(client_.get());
            mosquitto_loop_stop(client_.get(), true);
        }
    }

    const Filters& filters() const { return filters_; }

    void start() {
        if (started_) return;
        auto code = mosquitto_connect_async(client_.get(), address_.first.c_str(), address_.second, 15);
        if (code == MOSQ_ERR_SUCCESS) code = mosquitto_loop_start(client_.get());
        started_ = code == MOSQ_ERR_SUCCESS;
        if (!started_) reset("failed");
    }

    std::string state(const std::string& filter) {
        std::lock_guard lock(mutex_);
        auto it = states_.find(filter);
        return it == states_.end() ? "pending" : it->second;
    }

private:
    void reset(const std::string& status) {
        std::lock_guard lock(mutex_);
        mids_.clear();
        for (const auto& filter : filters_) states_[filter] = status;
    }

    static void connected(mosquitto* client, void* self, int result) {
        auto& listener = *static_cast<BrokerListener*>(self);
        listener.reset(result == 0 ? "pending" : "failed");
        if (result != 0) return;
        std::lock_guard lock(listener.mutex_);
        for (const auto& filter : listener.filters_) {
            int mid;
            if (mosquitto_subscribe(client, &mid, filter.c_str(), 1) == MOSQ_ERR_SUCCESS) {
                listener.mids_[mid] = filter;
            } else {
                listener.states_[filter] = "failed";
            }
        }
    }

    static void disconnected(mosquitto*, void* self, int) {
        static_cast<BrokerListener*>(self)->reset("failed");
    }

    static void subscribed(mosquitto*, void* self, int mid, int count, const int* granted) {
        auto& listener = *static_cast<BrokerListener*>(self);
        std::lock_guard lock(listener.mutex_);
        auto it = listener.mids_.find(mid);
        if (it == listener.mids_.end()) return;
        listener.states_[it->second] = count == 1 && granted && granted[0] >= 0 && granted[0] <= 2 ? "online" : "failed";
        listener.mids_.erase(it);
    }

    static void received(mosquitto*, void* self, const mosquitto_message* message) {
        if (message->payloadlen <= 0 || static_cast<std::size_t>(message->payloadlen) > max_frame_bytes) return;
        auto& listener = *static_cast<BrokerListener*>(self);
        try {
            auto frame = listener.gateway_.tag(std::string_view(static_cast<const char*>(message->payload),
                static_cast<std::size_t>(message->payloadlen)));
            const Json source = {{"host", listener.address_.first}, {"port", listener.address_.second},
                                 {"topic", message->topic}};
            enqueue(listener.spool_, Json{{"frame", std::move(frame)}, {"mqtt_topic", message->topic},
                                         {"mqtt_source", source}}.dump());
        } catch (const std::exception&) {
            std::cerr << "Cannot buffer a received MQTT frame.\n";
        }
    }

    Broker address_;
    Filters filters_;
    const Gateway& gateway_;
    RingSpool& spool_;
    std::unique_ptr<mosquitto, decltype(&mosquitto_destroy)> client_;
    std::mutex mutex_;
    std::map<std::string, std::string> states_;
    std::map<int, std::string> mids_;
    bool started_ = false;
};

Json assigned_tasks(const std::filesystem::path& directory, const Json& station, std::time_t now) {
    std::ifstream input(directory / "desired.json");
    if (!input) return Json::array();
    auto document = Json::parse(input, nullptr, false);
    if (!document.is_object() || document.value("station", Json{}) != station
            || !document.contains("time") || !document["time"].is_number_integer()
            || !document.contains("tasks") || !document["tasks"].is_array()) return Json::array();
    const auto stamp = document["time"].get<std::time_t>();
    if (stamp <= now - 30 || stamp > now + 2) return Json::array();
    return document["tasks"];
}

void listen(const Gateway& gateway, RingSpool& spool, const std::filesystem::path& directory,
            const std::string& endpoint) {
    const Json station = {{"project", gateway.project}, {"site", gateway.site}, {"gateway", gateway.id}};
    std::map<Broker, std::unique_ptr<BrokerListener>> brokers;
    auto update_at = std::chrono::steady_clock::now();
    auto deliver_at = update_at;
    auto delivery_delay = 250ms;
    while (!stopping) {
        const auto now = std::chrono::steady_clock::now();
        if (now >= update_at) {
            auto tasks = assigned_tasks(directory, station, std::time(nullptr));
            std::map<Broker, Filters> wanted;
            for (const auto& task : tasks) {
                if (!task.at("allowed").get<bool>()) continue;
                wanted[{task.at("host"), task.at("port")}].insert(task.at("topic"));
            }
            std::erase_if(brokers, [&](const auto& entry) {
                auto it = wanted.find(entry.first);
                return it == wanted.end() || it->second != entry.second->filters();
            });
            for (const auto& [broker, filters] : wanted) {
                auto& listener = brokers[broker];
                if (!listener) listener = std::make_unique<BrokerListener>(broker, filters, gateway, spool);
                listener->start();
            }
            Json receipts = Json::array();
            for (const auto& task : tasks) {
                auto listener = brokers.find({task.at("host"), task.at("port")});
                auto state = task.at("allowed").get<bool>() && listener != brokers.end()
                    ? listener->second->state(task.at("topic")) : "failed";
                receipts.push_back({{"id", task.at("id")}, {"generation", task.at("generation")}, {"state", state}});
            }
            const auto temporary = directory / "actual.tmp";
            std::ofstream out(temporary);
            out.exceptions(std::ios::failbit | std::ios::badbit);
            out << Json{{"station", station}, {"time", std::time(nullptr)}, {"tasks", receipts}};
            out.close();
            std::filesystem::rename(temporary, directory / "actual.json");
            update_at = now + 1s;
        }
        if (now >= deliver_at) {
            bool delivered = drain(spool, endpoint, 64, now + 100ms);
            delivery_delay = delivered ? 50ms : std::min(4000ms, delivery_delay * 2);
            deliver_at = now + delivery_delay;
        }
        std::this_thread::sleep_for(50ms);
    }
}
