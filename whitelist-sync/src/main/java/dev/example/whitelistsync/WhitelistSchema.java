package dev.example.whitelistsync;

import dev.example.sync.store.EntrySchema;
import dev.example.sync.store.FieldType;

/**
 * Layout of the shared whitelist: a {@code uuid} key plus a {@code username}.
 */
final class WhitelistSchema {

    static final String USERNAME = "username";

    static final EntrySchema SCHEMA
            = EntrySchema.builder("shared_whitelist", "uuid")
                    .field(USERNAME, FieldType.SHORT_TEXT)
                    .build();

    private WhitelistSchema() {
    }
}
