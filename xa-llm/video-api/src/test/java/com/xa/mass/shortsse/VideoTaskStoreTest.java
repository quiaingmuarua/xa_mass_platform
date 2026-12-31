package com.xa.mass.shortsse;

import com.xa.mass.server.assembly.controlplane.PgFixture;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.*;

class VideoTaskStoreTest {
    private static final VideoExchange.Origin ORIGIN = new VideoExchange.Origin("primary","first","channel","movie");

    @Test void retainedIdentitiesAreScopedAndCannotRegressOrSettleTwice(@TempDir Path directory) throws Exception {
        try (var db = PgFixture.open(directory)) {
            db.inTransaction(c -> {
                c.createStatement().executeUpdate("""
                    INSERT INTO platform.users(user_id,ordinal,display_name,role_id)
                    SELECT 'pilot',max(ordinal)+1,'Test','member' FROM platform.users
                    """);
                return null;
            });
            var store = new VideoTaskStore(db,2,null,null,null);
            var a = store.begin("pilot","key-a","movie","alias","channel",Map.of("duration",5),null,null,4,()->{});
            var b = store.begin("pilot","key-b","movie","alias","channel",Map.of(),null,null,4,()->{});
            var first = store.submitted(a,ORIGIN,"up-one",null);
            assertThat(store.submitted(a,ORIGIN,"up-one",null)).isEqualTo(first);
            assertThatThrownBy(() -> store.begin("pilot","key-a","movie","alias","channel",Map.of(),null,null,4,()->{}))
                    .isInstanceOfSatisfying(Failure.class, e -> assertThat(e.status).isEqualTo(429));
            var restored = new VideoTaskStore(db,2,null,null,null).restore();
            assertThat(restored).extracting(VideoTaskStore.Task::state).containsExactlyInAnyOrder("uncertain","queued");
            assertThat(restored).filteredOn(t -> t.id().equals(b.id())).extracting(VideoTaskStore.Task::upstream).containsOnlyNulls();
            assertThatThrownBy(() -> store.owned("pilot","key-b",a.id())).isInstanceOf(Failure.class);
            assertThatThrownBy(() -> store.owned("other","key-a",a.id())).isInstanceOf(Failure.class);
            assertThat(store.owned("pilot", null, a.id())).isEqualTo(first);
            var running = store.advance(first,new SeedanceProtocol.Status("running",1,2,Map.of(),null,null,null,Map.of()));
            assertThat(store.advance(running,new SeedanceProtocol.Status("queued",1,1,Map.of(),null,null,null,Map.of())))
                    .isEqualTo(running);
            assertThatThrownBy(() -> store.hide(running)).isInstanceOf(Failure.class);
            var terminal = store.advance(running,new SeedanceProtocol.Status("succeeded",1,3,Map.of("resolution","480p"),
                    900L,1000L,null,Map.of("video_url","https://example.com/video?secret=one")));
            assertThat(store.advance(first,new SeedanceProtocol.Status("failed",1,4,Map.of(),0L,null,"failed",Map.of())))
                    .isEqualTo(terminal);
            assertThat(terminal.details()).containsExactlyInAnyOrderEntriesOf(Map.of("duration",5,"resolution","480p"));
            assertThat(store.list(new VideoTaskStore.Filter("pilot","key-a","movie","succeeded",null,
                    List.of(a.id(),b.id()),null,null,true,1,10)).items()).containsExactly(terminal);
            store.hide(terminal);
            assertThatThrownBy(() -> store.owned("pilot",null,a.id())).isInstanceOf(Failure.class);
            assertThat(store.restore()).hasSize(1);
            db.inTransaction(c -> {
                try (var r = c.createStatement().executeQuery(
                        "SELECT count(*),sum(completion_tokens),bool_or(row_to_json(v)::text LIKE '%secret%') FROM llm.video_tasks v")) {
                    assertThat(r.next()).isTrue();
                    assertThat(r.getInt(1)).isEqualTo(2);
                    assertThat(r.getInt(2)).isEqualTo(900);
                    assertThat(r.getBoolean(3)).isFalse();
                }
                return null;
            });
        }
    }
}
