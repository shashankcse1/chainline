package com.chainline.connector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class SqlIdentifiersTest {
    @Test
    void quotesByDialect() {
        assertEquals("`customers`", SqlIdentifiers.quote("mysql", "customers"));
        assertEquals("[customers]", SqlIdentifiers.quote("sqlserver", "customers"));
        assertEquals("\"CUSTOMERS\"", SqlIdentifiers.quote("snowflake", "customers"));
        assertEquals("\"CUSTOMERS\"", SqlIdentifiers.quote("oracle", "customers"));
    }

    @Test
    void rejectsUnsafeIdentifiers() {
        assertThrows(IllegalArgumentException.class, () -> SqlIdentifiers.quote("mysql", "customers;drop"));
    }
}
