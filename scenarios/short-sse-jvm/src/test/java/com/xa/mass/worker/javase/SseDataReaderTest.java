package com.xa.mass.worker.javase;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SseDataReaderTest {
    @Test
    void readsUtf8EventsAcrossByteBoundariesAndAllLineEndings() throws IOException {
        byte[] utf8 = "\uFEFF:comment\r\ndata: 你🙂\rdata: second\r\rdata:\n\n".getBytes(StandardCharsets.UTF_8);
        var events = new ArrayList<String>();
        var fragmented = new ByteArrayInputStream(utf8) {
            @Override
            public synchronized int read(byte[] bytes, int offset, int length) {
                return super.read(bytes, offset, Math.min(1, length));
            }
        };
        SseDataReader.read(fragmented, events::add);
        assertEquals(List.of("你🙂\nsecond", ""), events);
    }

    @Test
    void rejectsOversizedUndelimitedInputAndTruncatedUtf8OrEvents() {
        for (byte[] invalid : List.of(
                "x".repeat(SseDataReader.MAX_EVENT_BYTES + 1).getBytes(StandardCharsets.UTF_8),
                "data: incomplete\n".getBytes(StandardCharsets.UTF_8),
                new byte[] {'d', 'a', 't', 'a', ':', (byte) 0xe2, '\n', '\n'})) {
            var events = new ArrayList<String>();
            assertThrows(IOException.class, () -> SseDataReader.read(new ByteArrayInputStream(invalid), events::add));
            assertEquals(List.of(), events);
        }
    }
}
