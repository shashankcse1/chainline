package com.chainline.engine;

import com.chainline.api.ApiException;
import com.chainline.config.ChainlineProperties;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

@Component
public class CircuitBreaker {
    private final ChainlineProperties properties;
    private final Map<String, State> states = new ConcurrentHashMap<>();

    public CircuitBreaker(ChainlineProperties properties) {
        this.properties = properties;
    }

    public void beforeCall(String connectionId) {
        State state = states.computeIfAbsent(connectionId, key -> new State());
        synchronized (state) {
            if ("open".equals(state.status)) {
                if (Instant.now().isAfter(state.openedAt.plusMillis(properties.getCircuitResetMs()))) {
                    state.status = "half_open";
                } else {
                    throw new ApiException(503, "Circuit open for connection " + connectionId);
                }
            }
        }
    }

    public void onSuccess(String connectionId) {
        State state = states.computeIfAbsent(connectionId, key -> new State());
        synchronized (state) {
            state.failures = 0;
            state.status = "closed";
            state.openedAt = null;
        }
    }

    public void onFailure(String connectionId) {
        State state = states.computeIfAbsent(connectionId, key -> new State());
        synchronized (state) {
            state.failures += 1;
            if (state.failures >= properties.getCircuitFailureThreshold() || "half_open".equals(state.status)) {
                state.status = "open";
                state.openedAt = Instant.now();
            }
        }
    }

    public Map<String, Object> snapshot(String connectionId) {
        State state = states.get(connectionId);
        if (state == null) {
            return Map.of("status", "closed", "failures", 0);
        }
        synchronized (state) {
            return Map.of(
                    "status", state.status,
                    "failures", state.failures,
                    "openedAt", state.openedAt == null ? "" : state.openedAt.toString());
        }
    }

    private static final class State {
        private String status = "closed";
        private int failures;
        private Instant openedAt;
    }
}
