package com.chainline.connector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.TextNode;
import org.junit.jupiter.api.Test;

class LdapFiltersTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void escapesFilterValuesAndBuildsAndFilter() throws Exception {
        var filter = mapper.readTree("""
                {
                  "and": [
                    { "attribute": "objectClass", "equals": "user" },
                    { "attribute": "sAMAccountName", "equals": "riley*(admin)" }
                  ]
                }
                """);
        assertEquals(
                "(&(objectClass=user)(sAMAccountName=riley\\2a\\28admin\\29))",
                LdapFilters.fromConfig(filter));
    }

    @Test
    void rejectsRawFilterStrings() {
        assertThrows(
                IllegalArgumentException.class,
                () -> LdapFilters.fromConfig(TextNode.valueOf("(&(objectClass=user)(sAMAccountName=riley.chen))")));
    }
}
