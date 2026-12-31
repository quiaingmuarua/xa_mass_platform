package com.xa.mass.shortsse;

import com.xa.mass.shortsse.VideoExchange.Origin;
import com.xa.mass.shortsse.VideoExchange.Reply;
import com.xa.mass.shortsse.VideoTaskStore.Task;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class VideoLookupTest {
    @Test void preciseReadsRotateAcrossModelsAndThrottlingSuspendsTheAccount() {
        var store = mock(VideoTaskStore.class);
        var exchange = mock(VideoExchange.class);
        var pending = IntStream.range(0, 32).mapToObj(i -> {
            var origin = new Origin("local", "seat", "film", "model" + i % 2);
            return new Task("job" + i, "user", "key", origin.model(), "alias", "film", origin,
                    "provider" + i, "running", 1, 1, Map.of(), null, null, null);
        }).toList();
        when(store.restore()).thenReturn(pending);
        when(exchange.singleLookup("film")).thenReturn(true);
        var reads = new ArrayList<String>();
        when(exchange.query(any(), any(), any())).thenAnswer(call -> {
            List<String> ids = call.getArgument(2);
            assertThat(ids).hasSize(1);
            assertThat((String)call.getArgument(1)).isEqualTo("lookup");
            var id = ids.getFirst();
            reads.add(id);
            if (reads.size() == 33) return new Reply(429, 60, "");
            return new Reply(200, 0, """
                    {"id":"%s","status":"running"}
                    """.formatted(id));
        });
        when(store.advance(any(), any())).thenAnswer(call -> call.getArgument(0));
        try (var lookup = new VideoLookup(store, exchange, mock(ManagedBuiltInChatHost.class))) {
            lookup.tick();
            assertThat(reads).hasSize(20).doesNotHaveDuplicates();
            lookup.tick();
            assertThat(reads).hasSize(33);
            assertThat(reads.subList(0, 32)).containsExactlyInAnyOrderElementsOf(pending.stream().map(Task::upstream).toList());
            lookup.tick();
            assertThat(reads).hasSize(33);
            verify(store, times(32)).advance(any(), argThat(s -> s.state().equals("running")));
        }
    }
}
