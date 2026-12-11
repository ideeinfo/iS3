package com.tongji.is3.poc.iot;

import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.PlatformException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;

@Component
class MonitoringAlertUpdates {
    private final Set<Subscription> subscriptions = new HashSet<>();

    synchronized SseEmitter subscribe(SessionIdentity identity) {
        if (subscriptions.size() >= 256) {
            throw new PlatformException(503, "ALERT_STREAM_BUSY", "告警推送连接已满，请稍后重连");
        }
        var emitter = new SseEmitter(30_000L);
        var subscription = new Subscription(identity, emitter);
        subscriptions.add(subscription);
        emitter.onCompletion(() -> remove(subscription));
        emitter.onTimeout(() -> remove(subscription));
        emitter.onError(error -> remove(subscription));
        send(subscription, "ready");
        return emitter;
    }

    @TransactionalEventListener
    public void changed(Change change) {
        for (var subscription : snapshot()) {
            var identity = subscription.identity();
            if (identity.projectId().equals(change.projectId())
                && (identity.allObjects() || identity.objectIds().contains(change.pointId()))) {
                send(subscription, "changed");
            }
        }
    }

    @Scheduled(fixedDelay = 12_000L)
    public void keepAlive() {
        for (var subscription : snapshot()) send(subscription, "heartbeat");
    }

    private void send(Subscription subscription, String name) {
        try {
            // 浏览器收到信号后重新鉴权并读取当前列表。
            subscription.emitter().send(SseEmitter.event().name(name).data("1"));
        } catch (IOException | IllegalStateException disconnected) {
            remove(subscription);
            subscription.emitter().complete();
        }
    }

    private synchronized ArrayList<Subscription> snapshot() {
        return new ArrayList<>(subscriptions);
    }

    private synchronized void remove(Subscription subscription) {
        subscriptions.remove(subscription);
    }

    record Change(String projectId, String pointId) {}
    private record Subscription(SessionIdentity identity, SseEmitter emitter) {}
}
