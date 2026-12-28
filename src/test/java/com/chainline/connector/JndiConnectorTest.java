package com.chainline.connector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.chainline.config.ChainlineProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.unboundid.ldap.listener.InMemoryDirectoryServer;
import com.unboundid.ldap.listener.InMemoryDirectoryServerConfig;
import com.unboundid.ldap.sdk.Entry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class JndiConnectorTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private InMemoryDirectoryServer server;
    private JndiConnector connector;
    private ObjectNode connection;

    @BeforeEach
    void startDirectory() throws Exception {
        InMemoryDirectoryServerConfig config = new InMemoryDirectoryServerConfig("dc=examplecorp,dc=com");
        config.addAdditionalBindCredentials("cn=chainline,dc=examplecorp,dc=com", "bind-secret");
        server = new InMemoryDirectoryServer(config);
        server.startListening();
        server.add(new Entry(
                "dn: dc=examplecorp,dc=com",
                "objectClass: top",
                "objectClass: domain",
                "dc: examplecorp"));
        server.add(new Entry(
                "dn: cn=chainline,dc=examplecorp,dc=com",
                "objectClass: top",
                "objectClass: person",
                "cn: chainline",
                "sn: chainline",
                "userPassword: bind-secret"));
        server.add(new Entry(
                "dn: cn=Riley Chen,dc=examplecorp,dc=com",
                "objectClass: top",
                "objectClass: person",
                "objectClass: organizationalPerson",
                "objectClass: inetOrgPerson",
                "cn: Riley Chen",
                "sn: Chen",
                "uid: riley.chen",
                "mail: riley.chen@examplecorp.com",
                "userPassword: riley-secret"));

        connector = new JndiConnector(mapper, new ChainlineProperties());
        connection = mapper.createObjectNode();
        connection.put("providerUrl", "ldap://127.0.0.1:" + server.getListenPort());
        connection.put("baseDn", "dc=examplecorp,dc=com");
        connection.put("bindDn", "cn=chainline,dc=examplecorp,dc=com");
        connection.put("password", "bind-secret");
        connection.put("authentication", "simple");
    }

    @AfterEach
    void stopDirectory() {
        if (server != null) {
            server.shutDown(true);
        }
    }

    @Test
    void searchesAndAuthenticatesOverJndi() throws Exception {
        ObjectNode search = mapper.createObjectNode();
        search.put("operation", "search");
        search.set("filter", mapper.readTree("""
                { "attribute": "uid", "equals": "riley.chen" }
                """));
        search.putArray("attributes").add("uid").add("mail");

        StepResult found = connector.execute(connection, search);
        assertTrue(found.success(), found.error());
        assertEquals(1, found.output().path("count").asInt());
        assertEquals("riley.chen@examplecorp.com", found.output().path("first").path("attributes").path("mail").asText());

        ObjectNode lookup = mapper.createObjectNode();
        lookup.put("operation", "lookup");
        lookup.put("dn", "cn=Riley Chen,dc=examplecorp,dc=com");
        lookup.putArray("attributes").add("mail");
        StepResult read = connector.execute(connection, lookup);
        assertTrue(read.success(), read.error());
        assertEquals("riley.chen@examplecorp.com", read.output().path("attributes").path("mail").asText());

        ObjectNode authenticate = mapper.createObjectNode();
        authenticate.put("operation", "authenticate");
        authenticate.put("principal", "cn=Riley Chen,dc=examplecorp,dc=com");
        authenticate.put("credentials", "riley-secret");
        StepResult bound = connector.execute(connection, authenticate);
        assertTrue(bound.success(), bound.error());
        assertTrue(bound.output().path("authenticated").asBoolean());
    }
}
