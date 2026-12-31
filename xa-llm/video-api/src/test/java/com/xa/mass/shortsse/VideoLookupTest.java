package com.xa.mass.shortsse;

import com.xa.mass.shortsse.VideoExchange.Origin;
import com.xa.mass.shortsse.VideoExchange.Reply;
import com.xa.mass.shortsse.VideoTaskStore.Task;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class VideoLookupTest {
    @Test void idleLookupDoesNotScanAndAnUncertainLocalLinkRetriesOnlyTheKnownIdentifiers() {
        var store=mock(VideoTaskStore.class);
        var exchange=mock(VideoExchange.class);
        var origin=new Origin("home","account","channel","movie");
        var intent=new Task("id","buyer","key","movie","alias","channel",null,null,"submitting",
                1000,1,1,Map.of(),null,null,null,null,null,null,null,false,false,null);
        var uncertain=new Task("id","buyer","key","movie","alias","channel",origin,null,"uncertain",
                1000,1,1,Map.of(),null,null,"video_submission_unknown",null,null,null,null,false,false,null);
        when(store.restore()).thenReturn(List.of());
        try(var lookup=new VideoLookup(store,exchange,mock(ManagedBuiltInChatHost.class))) {
            verify(store).restore();
            for(int i=0;i<100;i++) lookup.tick();
            verifyNoMoreInteractions(store);
            when(store.submitted(intent,origin,null,"video_submission_unknown"))
                    .thenThrow(new Failure(503,"video_storage_unavailable")).thenReturn(uncertain);
            assertThatThrownBy(()->lookup.submitted(intent,origin,null,"video_submission_unknown"))
                    .isInstanceOf(Failure.class);
            for(int i=0;i<100;i++) lookup.tick();
            verify(store,times(2)).submitted(intent,origin,null,"video_submission_unknown");
            verifyNoMoreInteractions(store);
            verifyNoInteractions(exchange);
        }
    }

    @Test void preciseReadsRotateAcrossModelsAndThrottlingSuspendsTheAccount() {
        var store = mock(VideoTaskStore.class);
        var exchange = mock(VideoExchange.class);
        var pending = IntStream.range(0, 32).mapToObj(i -> {
            var origin = new Origin("local", "seat", "film", "model" + i % 2);
            return new Task("job" + i, "user", "key", origin.model(), "alias", "film", origin,
                    "provider" + i, "running", 1000, 1, 1, Map.of(), null, null, null,null,null,null,null,false,false,null);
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
