package com.matrix.search.storage;

import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;

public final class StoredInstant {

    private static final DateTimeFormatter FORMAT = new DateTimeFormatterBuilder().appendInstant(9).toFormatter();

    private StoredInstant() {
    }

    // A fixed fractional precision keeps UTC timestamps sortable as SQLite text.
    public static String format(Instant instant) {
        return FORMAT.format(instant);
    }
}
