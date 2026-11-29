package com.astral.job.api;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.springframework.stereotype.Component;

@Component
public final class JobHandlerRegistry {
    private final Map<String, JobHandler> handlers;

    public JobHandlerRegistry(Collection<JobHandler> candidates) {
        Map<String, JobHandler> indexed = new LinkedHashMap<>();
        for (JobHandler handler : candidates) {
            Objects.requireNonNull(handler, "handler");
            String type = requireType(handler.type());
            if (indexed.putIfAbsent(type, handler) != null) {
                throw new IllegalStateException("Duplicate JobHandler type: " + type);
            }
        }
        handlers = Map.copyOf(indexed);
    }

    public JobHandler require(String type) {
        JobHandler handler = handlers.get(requireType(type));
        if (handler == null) {
            throw new HandlerUnavailableException(type);
        }
        return handler;
    }

    public Map<String, Object> describe() {
        Map<String, Object> result = new LinkedHashMap<>();
        handlers.forEach((type, handler) -> result.put(
                type,
                Map.of(
                        "type", type,
                        "parameterSchema", Map.copyOf(handler.parameterSchema()),
                        "capabilities",
                                handler.capabilities().stream()
                                        .map(Enum::name)
                                        .sorted()
                                        .toList())));
        return Map.copyOf(result);
    }

    private static String requireType(String type) {
        if (type == null || type.isBlank() || type.length() > 64 || !type.matches("[A-Z][A-Z0-9_]*")) {
            throw new IllegalArgumentException("Invalid handler type");
        }
        return type;
    }

    public static final class HandlerUnavailableException extends RuntimeException {
        public HandlerUnavailableException(String type) {
            super("Registered handler is unavailable: " + (type == null ? "unknown" : type));
        }
    }
}
