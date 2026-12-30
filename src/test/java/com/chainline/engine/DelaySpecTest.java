package com.chainline.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class DelaySpecTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void readsSecondsMinutesHoursAndDurationText() {
        assertEquals(2_000, DelaySpec.delayMs(step("delaySeconds", 2), 0, 86_400_000));
        assertEquals(120_000, DelaySpec.delayMs(step("minutes", 2), 0, 86_400_000));
        assertEquals(3_600_000, DelaySpec.delayMs(text("delay", "1h"), 0, 86_400_000));
        assertEquals(500, DelaySpec.delayMs(text("delay", "500ms"), 0, 86_400_000));
        assertEquals(30_000, DelaySpec.delayMs(step("delayMs", 30_000), 0, 86_400_000));
    }

    @Test
    void waitsUntilAnIsoDate() {
        long now = Instant.parse("2026-12-29T00:00:00Z").toEpochMilli();
        ObjectNode step = mapper.createObjectNode();
        step.put("until", "2026-12-29T00:00:02Z");
        assertEquals(2_000, DelaySpec.delayMs(step, now, 86_400_000));

        ObjectNode past = mapper.createObjectNode();
        past.put("date", "2026-12-28");
        assertEquals(0, DelaySpec.delayMs(past, now, 86_400_000));
    }

    @Test
    void rejectsADelayPastTheMaximum() {
        assertThrows(IllegalArgumentException.class, () -> DelaySpec.delayMs(text("delay", "2d"), 0, 86_400_000));
    }

    private ObjectNode step(String field, int value) {
        ObjectNode node = mapper.createObjectNode();
        node.put(field, value);
        return node;
    }

    private ObjectNode text(String field, String value) {
        ObjectNode node = mapper.createObjectNode();
        node.put(field, value);
        return node;
    }
}
