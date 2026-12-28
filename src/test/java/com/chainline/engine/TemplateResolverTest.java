package com.chainline.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

class TemplateResolverTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final TemplateResolver resolver = new TemplateResolver(mapper);

    @Test
    void preservesObjectWhenTemplateIsWholeValue() {
        ObjectNode context = mapper.createObjectNode();
        context.putObject("input").put("orderId", "1001");
        context.putObject("steps").putObject("fetchOrder").putObject("body").put("customerId", "c-9");

        var resolved = resolver.resolve(mapper.valueToTree("{{steps.fetchOrder.body}}"), context);
        assertEquals("c-9", resolved.path("customerId").asText());
    }

    @Test
    void preservesArrayAndReadsIndexedItems() {
        ObjectNode context = mapper.createObjectNode();
        var body = context.putObject("steps").putObject("search").putArray("body");
        body.addObject().put("id", "riley.chen").put("name", "Riley Chen");
        body.addObject().put("id", "morgan.lee").put("name", "Morgan Lee");

        var whole = resolver.resolve(mapper.valueToTree("{{steps.search.body}}"), context);
        assertEquals(2, whole.size());
        assertEquals("riley.chen", resolver.lookup("steps.search.body.0.id", context).asText());
        assertEquals("Morgan Lee", resolver.resolve(mapper.valueToTree("{{steps.search.body.1.name}}"), context).asText());
    }

    @Test
    void interpolatesPathInsideText() {
        ObjectNode context = mapper.createObjectNode();
        context.putObject("input").put("orderId", "1001");
        var resolved = resolver.resolve(mapper.valueToTree("/mock/orders/{{input.orderId}}"), context);
        assertEquals("/mock/orders/1001", resolved.asText());
    }
}
