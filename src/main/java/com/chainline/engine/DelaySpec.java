package com.chainline.engine;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class DelaySpec {
    private static final Pattern DURATION = Pattern.compile(
            "^\\s*(\\d+(?:\\.\\d+)?)\\s*(ms|millisecond|milliseconds|s|sec|secs|second|seconds|m|min|mins|minute|minutes|h|hr|hrs|hour|hours|d|day|days)\\s*$",
            Pattern.CASE_INSENSITIVE);

    private DelaySpec() {}

    public static long delayMs(JsonNode step, long nowMs, long maxMs) {
        if (step == null || step.isNull() || step.isMissingNode()) {
            return 0;
        }
        Long until = untilMs(step);
        long delay = until != null ? Math.max(0, until - nowMs) : durationMs(step);
        if (delay > maxMs) {
            throw new IllegalArgumentException("Delay exceeds the maximum of " + maxMs + " ms");
        }
        return delay;
    }

    private static long durationMs(JsonNode step) {
        if (has(step, "until") || has(step, "at") || has(step, "date")) {
            return 0;
        }
        if (has(step, "delay")) {
            return parseDuration(step.get("delay"));
        }
        if (has(step, "delayDays") || has(step, "days")) {
            return unit(step, "delayDays", "days", 86_400_000L);
        }
        if (has(step, "delayHours") || has(step, "hours")) {
            return unit(step, "delayHours", "hours", 3_600_000L);
        }
        if (has(step, "delayMinutes") || has(step, "minutes")) {
            return unit(step, "delayMinutes", "minutes", 60_000L);
        }
        if (has(step, "delaySeconds") || has(step, "seconds") || has(step, "delaySec")) {
            return unit(step, "delaySeconds", "seconds", 1_000L, "delaySec");
        }
        if (has(step, "delayMs") || has(step, "ms")) {
            return unit(step, "delayMs", "ms", 1L);
        }
        return 0;
    }

    private static long unit(JsonNode step, String primary, String alias, long multiplier, String... extra) {
        JsonNode node = step.get(primary);
        if (node == null || node.isNull() || node.isMissingNode()) {
            node = step.get(alias);
        }
        if ((node == null || node.isNull() || node.isMissingNode()) && extra.length > 0) {
            node = step.get(extra[0]);
        }
        return Math.round(number(node) * multiplier);
    }

    private static long parseDuration(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return 0;
        }
        if (node.isNumber()) {
            return Math.max(0, node.asLong());
        }
        String text = node.asText("").trim();
        if (text.isEmpty()) {
            return 0;
        }
        if (text.chars().allMatch(ch -> Character.isDigit(ch) || ch == '.')) {
            return Math.max(0, Math.round(Double.parseDouble(text)));
        }
        Matcher matcher = DURATION.matcher(text);
        if (!matcher.matches()) {
            throw new IllegalArgumentException("Delay must be milliseconds or a duration such as 30s, 5m, 2h, or 1d");
        }
        double amount = Double.parseDouble(matcher.group(1));
        String unit = matcher.group(2).toLowerCase(Locale.ROOT);
        long multiplier = switch (unit) {
            case "ms", "millisecond", "milliseconds" -> 1L;
            case "s", "sec", "secs", "second", "seconds" -> 1_000L;
            case "m", "min", "mins", "minute", "minutes" -> 60_000L;
            case "h", "hr", "hrs", "hour", "hours" -> 3_600_000L;
            case "d", "day", "days" -> 86_400_000L;
            default -> throw new IllegalArgumentException("Unsupported delay unit: " + unit);
        };
        return Math.max(0, Math.round(amount * multiplier));
    }

    private static Long untilMs(JsonNode step) {
        JsonNode node = first(step, "until", "at", "date");
        if (node == null) {
            return null;
        }
        String text = node.asText("").trim();
        if (text.isEmpty()) {
            throw new IllegalArgumentException("Delay date is empty");
        }
        try {
            return Instant.parse(text).toEpochMilli();
        } catch (DateTimeParseException ignored) {
            // Try the other accepted date forms below.
        }
        try {
            return OffsetDateTime.parse(text).toInstant().toEpochMilli();
        } catch (DateTimeParseException ignored) {
            // Try a local date-time next.
        }
        try {
            return LocalDateTime.parse(text).toInstant(ZoneOffset.UTC).toEpochMilli();
        } catch (DateTimeParseException ignored) {
            // Try a calendar date next.
        }
        try {
            return LocalDate.parse(text).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli();
        } catch (DateTimeParseException ex) {
            throw new IllegalArgumentException("Delay date must be an ISO date or date-time");
        }
    }

    private static JsonNode first(JsonNode step, String... names) {
        for (String name : names) {
            if (has(step, name)) {
                return step.get(name);
            }
        }
        return null;
    }

    private static boolean has(JsonNode step, String name) {
        return step.has(name) && !step.get(name).isNull() && !step.get(name).isMissingNode()
                && !(step.get(name).isTextual() && step.get(name).asText().isBlank());
    }

    private static double number(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return 0;
        }
        if (node.isNumber()) {
            return node.asDouble();
        }
        String text = node.asText("").trim();
        if (text.isEmpty()) {
            return 0;
        }
        try {
            return Double.parseDouble(text);
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("Delay amount must be a number");
        }
    }
}
