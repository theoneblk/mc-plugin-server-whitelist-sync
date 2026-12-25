package dev.example.whitelistsync;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

import dev.example.sync.store.FieldType;

class WhitelistSchemaTest {

    @Test
    void schemaDefinesTheSharedLayout() {
        assertEquals("uuid", WhitelistSchema.SCHEMA.keyField());
        assertEquals(
                "shared_whitelist",
                WhitelistSchema.SCHEMA.defaultName()
        );
        assertEquals(1, WhitelistSchema.SCHEMA.fields().size());
        assertEquals(
                FieldType.SHORT_TEXT,
                WhitelistSchema.SCHEMA.field("username").type()
        );
    }
}
