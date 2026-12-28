package com.chainline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"chainline.api-auth-enabled=true", "chainline.api-key=test-chainline-key"})
class ApiAuthTest {
    @Autowired
    TestRestTemplate rest;

    @Test
    void managementApiRequiresTheConfiguredKey() {
        assertEquals(HttpStatus.OK, rest.getForEntity("/health", String.class).getStatusCode());

        ResponseEntity<String> missing = rest.getForEntity("/api/connections", String.class);
        assertEquals(HttpStatus.UNAUTHORIZED, missing.getStatusCode());
        assertTrue(missing.getBody() != null && missing.getBody().contains("API authentication failed"));

        HttpHeaders wrong = new HttpHeaders();
        wrong.setBearerAuth("wrong-key");
        ResponseEntity<String> denied = rest.exchange("/api/connections", HttpMethod.GET, new HttpEntity<>(wrong), String.class);
        assertEquals(HttpStatus.UNAUTHORIZED, denied.getStatusCode());

        HttpHeaders allowed = new HttpHeaders();
        allowed.set("X-Chainline-Key", "test-chainline-key");
        ResponseEntity<String> accepted = rest.exchange("/api/connections", HttpMethod.GET, new HttpEntity<>(allowed), String.class);
        assertEquals(HttpStatus.OK, accepted.getStatusCode());

        ResponseEntity<String> hook = rest.postForEntity("/api/hooks/missing-workflow", "{}", String.class);
        assertEquals(HttpStatus.NOT_FOUND, hook.getStatusCode());
    }
}
