package com.tomato.live.tracking.service;

import com.tomato.live.tracking.dto.TrackingUpdate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

@Component
public class TrackingEmitterRegistry {

    private final ConcurrentHashMap<
            UUID, CopyOnWriteArrayList<SseEmitter>> emitters =
            new ConcurrentHashMap<>();

    private final long timeoutMs;

    public TrackingEmitterRegistry(
            @Value("${tracking.emitter.timeout-ms:1800000}")
            long timeoutMs) {
        this.timeoutMs = timeoutMs;
    }

    public SseEmitter subscribe(UUID orderId) {
        SseEmitter emitter = new SseEmitter(timeoutMs);

        emitters.computeIfAbsent(
                orderId, ignored -> new CopyOnWriteArrayList<>()
        ).add(emitter);

        Runnable cleanup = () -> remove(orderId, emitter);

        emitter.onCompletion(cleanup);
        emitter.onTimeout(() -> {
            cleanup.run();
            emitter.complete();
        });
        emitter.onError(error -> cleanup.run());

        return emitter;
    }

    public void sendInitial(
            UUID orderId,
            SseEmitter emitter,
            TrackingUpdate update) {

        try {
            emitter.send(SseEmitter.event()
                    .name("tracking")
                    .id(UUID.randomUUID().toString())
                    .data(update));
        } catch (IOException | IllegalStateException exception) {
            remove(orderId, emitter);
            emitter.completeWithError(exception);
        }
    }

    public void publish(UUID orderId, TrackingUpdate update) {
        CopyOnWriteArrayList<SseEmitter> subscribers =
                emitters.get(orderId);

        if (subscribers == null) {
            return;
        }

        for (SseEmitter emitter : subscribers) {
            try {
                emitter.send(SseEmitter.event()
                        .name("tracking")
                        .id(UUID.randomUUID().toString())
                        .data(update));
            } catch (IOException | IllegalStateException exception) {
                remove(orderId, emitter);
                emitter.completeWithError(exception);
            }
        }
    }

    public void complete(UUID orderId) {
        CopyOnWriteArrayList<SseEmitter> subscribers =
                emitters.remove(orderId);

        if (subscribers == null) {
            return;
        }

        subscribers.forEach(SseEmitter::complete);
    }

    public Set<UUID> activeOrderIds() {
        return Set.copyOf(emitters.keySet());
    }

    private void remove(UUID orderId, SseEmitter emitter) {
        CopyOnWriteArrayList<SseEmitter> subscribers =
                emitters.get(orderId);

        if (subscribers == null) {
            return;
        }

        subscribers.remove(emitter);

        if (subscribers.isEmpty()) {
            emitters.remove(orderId, subscribers);
        }
    }
}
