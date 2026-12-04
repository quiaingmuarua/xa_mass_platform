package com.xa.mass.client;

import java.util.Objects;

/** Exact bytes of a finite results export and its server-reported row count. */
public record CsvExport(byte[] bytes, long count) {
    public CsvExport {
        bytes = Objects.requireNonNull(bytes).clone();
        if (count < 0) throw new IllegalArgumentException("Export count must be non-negative");
    }

    @Override public byte[] bytes() {
        return bytes.clone();
    }
}
