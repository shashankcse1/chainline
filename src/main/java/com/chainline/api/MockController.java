package com.chainline.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/mock")
public class MockController {
    private final Map<String, AtomicInteger> attempts = new ConcurrentHashMap<>();
    private volatile boolean gateOpen = false;

    @GetMapping("/orders/{id}")
    public ObjectNode order(@PathVariable String id) {
        ObjectNode order = JsonNodeFactory.instance.objectNode();
        order.put("id", id);
        order.put("customerId", "c-9");
        order.put("total", 128.4);
        order.putArray("items").addObject().put("sku", "SKU-22").put("qty", 2);
        return order;
    }

    @GetMapping("/search")
    public List<ObjectNode> search(@RequestParam(defaultValue = "") String q) {
        if (q.isBlank() || "missing".equals(q)) {
            return List.of();
        }
        if ("all".equals(q)) {
            return List.of(person("riley.chen", "Riley Chen"), person("morgan.lee", "Morgan Lee"));
        }
        return List.of(person(q, "Riley Chen"));
    }

    private ObjectNode person(String id, String name) {
        ObjectNode match = JsonNodeFactory.instance.objectNode();
        match.put("id", id);
        match.put("name", name);
        return match;
    }

    @GetMapping("/collections")
    public ObjectNode collections(@RequestParam(defaultValue = "0") int count) {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        var items = body.putArray("items");
        for (int i = 0; i < count; i++) {
            items.addObject().put("id", "item-" + (i + 1));
        }
        return body;
    }

    @GetMapping("/customers/{id}")
    public ObjectNode customer(@PathVariable String id) {
        ObjectNode customer = JsonNodeFactory.instance.objectNode();
        customer.put("id", id);
        customer.put("name", "Riley Chen");
        customer.put("email", "riley.chen@examplecorp.com");
        return customer;
    }

    @PostMapping("/shipments")
    public ObjectNode shipment(@RequestBody JsonNode body) {
        ObjectNode shipment = JsonNodeFactory.instance.objectNode();
        shipment.put("shipmentId", "shp-" + body.path("orderId").asText("unknown"));
        shipment.put("status", "created");
        shipment.set("request", body);
        return shipment;
    }

    @PutMapping("/inventory")
    public ObjectNode inventory(@RequestBody JsonNode body) {
        ObjectNode result = JsonNodeFactory.instance.objectNode();
        result.put("updated", true);
        result.set("request", body);
        return result;
    }

    @GetMapping("/unstable")
    public ResponseEntity<ObjectNode> unstable(@RequestParam(defaultValue = "default") String key) {
        int attempt = attempts.computeIfAbsent(key, ignored -> new AtomicInteger()).incrementAndGet();
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("attempt", attempt);
        if (attempt < 3) {
            body.put("status", "unavailable");
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(body);
        }
        body.put("status", "ready");
        return ResponseEntity.ok(body);
    }

    @PostMapping("/unstable/reset")
    public Map<String, String> reset(@RequestParam(defaultValue = "default") String key) {
        attempts.remove(key);
        return Map.of("reset", key);
    }

    @GetMapping("/slow")
    public ObjectNode slow() throws InterruptedException {
        Thread.sleep(1200);
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("status", "done");
        return body;
    }

    @GetMapping("/gate")
    public ResponseEntity<ObjectNode> gate() {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        if (!gateOpen) {
            body.put("status", "closed");
            return ResponseEntity.status(HttpStatus.CONFLICT).body(body);
        }
        body.put("status", "open");
        return ResponseEntity.ok(body);
    }

    @PostMapping("/gate/open")
    public Map<String, Object> openGate() {
        gateOpen = true;
        return Map.of("open", true);
    }

    @PostMapping("/gate/close")
    public Map<String, Object> closeGate() {
        gateOpen = false;
        return Map.of("open", false);
    }

    @GetMapping("/pages")
    public ObjectNode pages(@RequestParam(defaultValue = "") String cursor) {
        int page = cursor == null || cursor.isBlank() ? 0 : Integer.parseInt(cursor);
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        var items = body.putArray("items");
        items.addObject().put("id", "row-" + (page * 2 + 1));
        items.addObject().put("id", "row-" + (page * 2 + 2));
        if (page < 2) {
            body.put("next", String.valueOf(page + 1));
        } else {
            body.putNull("next");
        }
        return body;
    }

    @GetMapping("/jobs/{id}")
    public ObjectNode job(@PathVariable String id) {
        int attempt = attempts.computeIfAbsent("job-" + id, ignored -> new AtomicInteger()).incrementAndGet();
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("id", id);
        body.put("attempt", attempt);
        body.put("status", attempt < 3 ? "pending" : "complete");
        return body;
    }

    @PostMapping("/shipments/cancel")
    public ObjectNode cancelShipment(@RequestBody JsonNode body) {
        ObjectNode result = JsonNodeFactory.instance.objectNode();
        result.put("cancelled", true);
        result.put("shipmentId", body.path("shipmentId").asText(""));
        return result;
    }

    @GetMapping("/erp")
    public ResponseEntity<ObjectNode> erp() {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("status", "unavailable");
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(body);
    }

    @GetMapping("/status")
    public ObjectNode status(@RequestParam(defaultValue = "open") String value) {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("status", value);
        return body;
    }

    @PostMapping("/form")
    public ObjectNode form(@RequestParam Map<String, String> fields) {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("ok", true);
        fields.forEach(body::put);
        return body;
    }

    @PostMapping("/upload")
    public ObjectNode upload(@RequestBody(required = false) String body) {
        ObjectNode result = JsonNodeFactory.instance.objectNode();
        result.put("ok", true);
        result.put("bytes", body == null ? 0 : body.length());
        return result;
    }

    @GetMapping("/download")
    public ResponseEntity<byte[]> download() {
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, "text/plain")
                .body("chainline-file".getBytes());
    }

    @PostMapping("/graphql")
    public ObjectNode graphql(@RequestBody JsonNode body) {
        ObjectNode result = JsonNodeFactory.instance.objectNode();
        String query = body.path("query").asText("");
        if (query.contains("fail")) {
            result.putArray("errors").addObject().put("message", "order missing");
            return result;
        }
        ObjectNode data = result.putObject("data");
        data.put("echo", query);
        return result;
    }

    @PostMapping(value = "/soap", produces = MediaType.TEXT_XML_VALUE)
    public String soap(@RequestBody(required = false) String body) {
        return "<Envelope><Body><Result>ok</Result></Body></Envelope>";
    }

    @PostMapping(value = "/soap-fault", produces = MediaType.TEXT_XML_VALUE)
    public String soapFault(@RequestBody(required = false) String body) {
        return "<Envelope><Body><Fault><faultcode>Server</faultcode><faultstring>order missing</faultstring></Fault></Body></Envelope>";
    }

    @GetMapping("/token")
    public ObjectNode token() {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("access_token", "mock-token");
        body.put("expires_in", 300);
        return body;
    }

    @PostMapping(value = "/token", consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE)
    public ObjectNode tokenGrant(
            @RequestParam(required = false) String grant_type,
            @RequestParam(required = false) String refresh_token,
            @RequestParam(required = false) String assertion) {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        if ("refresh_token".equals(grant_type) && "refresh-1".equals(refresh_token)) {
            body.put("access_token", "refresh-access");
        } else if ("urn:ietf:params:oauth:grant-type:jwt-bearer".equals(grant_type) && assertion != null && assertion.contains(".")) {
            body.put("access_token", "jwt-access");
        } else {
            body.put("access_token", "mock-token");
        }
        body.put("expires_in", 300);
        return body;
    }

    @GetMapping("/secure")
    public ResponseEntity<ObjectNode> secure(@org.springframework.web.bind.annotation.RequestHeader(value = "Authorization", required = false) String authorization) {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        if (authorization == null || !authorization.startsWith("Bearer ")) {
            body.put("error", "missing bearer");
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(body);
        }
        body.put("access", authorization.substring("Bearer ".length()));
        return ResponseEntity.ok(body);
    }

    @GetMapping("/page-number")
    public ObjectNode pageNumber(@RequestParam(defaultValue = "1") int page) {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        var items = body.putArray("items");
        if (page <= 2) {
            items.addObject().put("id", "p" + page + "-1");
            items.addObject().put("id", "p" + page + "-2");
        }
        body.put("page", page);
        return body;
    }

    @GetMapping("/page-offset")
    public ObjectNode pageOffset(@RequestParam(defaultValue = "0") int offset, @RequestParam(defaultValue = "2") int limit) {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        var items = body.putArray("items");
        for (int i = 0; i < limit && offset + i < 5; i++) {
            items.addObject().put("id", "o-" + (offset + i));
        }
        return body;
    }

    @GetMapping("/page-link")
    public ResponseEntity<ObjectNode> pageLink(@RequestParam(defaultValue = "1") int page) {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.putArray("items").addObject().put("id", "l-" + page);
        ResponseEntity.BodyBuilder builder = ResponseEntity.ok();
        if (page < 3) {
            builder.header("Link", "</mock/page-link?page=" + (page + 1) + ">; rel=\"next\"");
        }
        return builder.body(body);
    }
}
