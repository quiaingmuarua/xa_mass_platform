package com.xa.mass.shortsse;

import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.user.UserDirectory;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.ObjectMapper;
import static org.assertj.core.api.Assertions.*;

class UsageTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final InMemoryCallObserver memory = new InMemoryCallObserver();
    private final ChatResources resources = ChatResources.declare("model", List.of(
            new ChatResources.Declaration("model", false, List.of("alias")),
            new ChatResources.Declaration("secret", false, null)), 32, 64, 60000);
    private final ChatChannel channel = new ChatChannel(null, new ChatScenarioConfiguration(resources).chatProject(), resources, true);
    private final UsageController api = new UsageController(channel, memory);

    static TaskCaller user(String id, boolean admin, String... permissions) {
        String role = admin ? "admin" : "operator";
        return TaskCaller.fromDirectory(new UserDirectory.User(id, id, role, List.of("chat")),
                new UserDirectory.Role(role, role, admin ? java.util.stream.Stream.concat(
                        java.util.Arrays.stream(permissions),java.util.stream.Stream.of("platform.manage","projects.manage")).toList()
                        : List.of(permissions), "own", admin ? "all" : "assigned", "/chat"));
    }

    private static final TaskCaller ME = user("1001", false, "chat.use");
    private static final TaskCaller VIEWER = user("1002", false, "chat.use", "runtime.view");
    private static final TaskCaller ADMIN = user("1000", true, "chat.use");

    private UsageController.UsagePage page(TaskCaller caller, String... params) {
        var request = new MockHttpServletRequest();
        for (int i = 0; i < params.length; i += 2) request.addParameter(params[i], params[i + 1]);
        var response = new MockHttpServletResponse();
        try {
            return api.page(caller, request, response);
        } finally {
            assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
        }
    }

    private void record(String user, String model) {
        var call = new MessageObservation(memory, user);
        call.model = model;
        call.requestedModel = "alias";
        call.messageId = UUID.randomUUID().toString();
        call.taskId = "rpc-observer-only";
        call.workerId = "worker";
        call.metadata(200, "reused", new ProviderAffinity.Provider("private-host", "p"),
                new ProviderAffinity.Provider("private-host", "p"));
        call.upstream(JSON.readTree("""
                {"upstreamRequestModel":"vendor/name","apiProvider":"service","usageType":"subscription"}
                """));
        call.receiptVerified = call.terminalWritten = call.submitted = true;
        call.finish(200);
    }

    @Test void privateReadsCannotBeExpandedWithSearchOrCursor() {
        record("1001", "model");
        record("1002", "model");
        record("1001", "model");
        var first = page(ME, "limit", "1");
        assertThat(first.summary().finished()).isEqualTo(2);
        assertThat(first.recent()).hasSize(1);
        assertThat(first.recent().getFirst().upstreamRequestModel()).isEqualTo("vendor/name");
        assertThat(JSON.writeValueAsString(first)).doesNotContain("private-host", "preferredProvider", "apiProvider", "usageType");
        var details = page(VIEWER).recent().getFirst();
        assertThat(first.recent().getFirst().taskId()).isNull();
        assertThat(details.taskId()).isEqualTo("rpc-observer-only");
        assertThat(details.apiProvider()).isEqualTo("service");
        assertThat(details.usageType()).isEqualTo("subscription");
        assertThat(first.recent().getFirst().userId()).isEqualTo("1001");
        assertThat(page(VIEWER).recent().getFirst().provider()).isEqualTo("private-host/p");
        String other = page(VIEWER).recent().getFirst().messageId();
        assertThat(page(ME, "messageId", other).recent()).isEmpty();
        record("1001", "model");
        var next = page(ME, "cursor", first.nextCursor());
        assertThat(next.recent()).extracting(UsageController.RecentCall::sequence).containsExactly(1L);
        assertThat(page(ME, "model", "model", "outcome", "rejected").summary().finished()).isEqualTo(3);
        var all = page(ADMIN, "scope", "global");
        assertThat(all.summary().finished()).isEqualTo(4);
        assertThat(JSON.writeValueAsString(all)).doesNotContain("apiProvider", "usageType","rpc-observer-only");
        assertThat(all.recent().getFirst().provider()).isEqualTo("private-host/p");
        assertThat(all.recent().getFirst().workerId()).isNull();
        assertThat(first.recent().getFirst().workerId()).isNull();
        assertThat(details.workerId()).isEqualTo("worker");
        var ids = page(ADMIN, "scope", "global", "view", "users", "limit", "1");
        assertThat(ids.users().getFirst().userId()).isEqualTo("1001");
        assertThat(page(ADMIN, "scope", "global", "view", "users", "cursor", ids.nextCursor())
                .users().getFirst().userId()).isEqualTo("1002");
        for (String[] bad : List.of(new String[]{"scope","global"}, new String[]{"view","users"},
                new String[]{"limit","101"}, new String[]{"limit","0"}, new String[]{"limit","1","limit","2"},
                new String[]{"cursor",first.nextCursor()}, new String[]{"userId","1001"},
                new String[]{"model","unknown"}, new String[]{"model","alias"}, new String[]{"outcome","x"}))
            assertThatThrownBy(() -> page(VIEWER, bad)).isInstanceOf(ServerException.class);
        assertThatThrownBy(() -> page(user("1003", false, "runtime.view"))).isInstanceOf(ServerException.class);
        var req = new MockHttpServletRequest();
        req.addParameter("cursor", first.nextCursor());
        var empty = new UsageController(channel, new InMemoryCallObserver());
        assertThatThrownBy(() -> empty.page(ME, req, new MockHttpServletResponse())).isInstanceOf(ServerException.class);
        assertThat(new UsageController(channel, null).page(ME, new MockHttpServletRequest(),
                new MockHttpServletResponse()).enabled()).isFalse();
    }

    @Test void missingAndInvalidOptionalFactsCannotChangeBusinessOrAccounting() {
        for (String meta : List.of("{}", """
                {"upstreamRequestModel":"../bad","apiProvider":"in/valid","usageType":"hidden"}
                """, """
                {"upstreamRequestModel":42,"apiProvider":["not a name"],"usageType":null}
                """)) {
            var call = new MessageObservation(memory, "1002");
            call.model = "model";
            call.submitted = call.receiptVerified = call.terminalWritten = true;
            call.upstream(JSON.readTree(meta));
            call.finish(200);
        }
        var result = page(VIEWER, "model", "model");
        assertThat(result.summary().finished()).isEqualTo(3);
        assertThat(result.recent()).allSatisfy(row -> {
            assertThat(row.upstreamRequestModel()).isNull();
            assertThat(row.apiProvider()).isNull();
            assertThat(row.usageType()).isNull();
            assertThat(row.outcome()).isEqualTo(CallObserver.Outcome.completed);
        });
    }

    @Test void lastValidNativeCumulativeFieldWinsAndPartialEvidenceStaysSeparate() {
        var call = new MessageObservation(memory, "1001");
        call.message(JSON.readTree("""
                {"usage":{"input_tokens":3,"output_tokens":1,"cache_read_input_tokens":0}}"""), false);
        call.message(JSON.readTree("""
                {"usage":{"input_tokens":-2,"output_tokens":7,"cache_creation_input_tokens":1.5}}"""), true);
        call.message(JSON.readTree("""
                {"usage":{"input_tokens":9223372036854775808,"output_tokens":"token"}}"""), true);
        call.metadata(429, "independent", null, null);
        call.fail(CallObserver.Outcome.interrupted, "delivery");
        call.finish(429);
        var summary = page(ME).summary();
        assertThat(summary.outcomes().get(CallObserver.Outcome.upstream_error)).isOne();
        assertThat(summary.tokens().output().samples()).isZero();
        var t = summary.partialTokens();
        assertThat(t.input().total()).isEqualTo(3);
        assertThat(t.output().total()).isEqualTo(7);
        assertThat(t.cacheRead().samples()).isOne();
        assertThat(t.cacheCreation().samples()).isZero();
        assertThat(summary.averageFirstTextMs()).isNull();
        assertThat(summary.unattributed()).isOne();
        assertThat(page(ME).recent().getFirst().tokens().cacheCreation()).isNull();
    }

    @Test void concurrentSnapshotsConserveTotalsAndIndependentEvictionBudgets() {
        IntStream.range(0, 24000).parallel().forEach(i -> {
            String user = Integer.toString(1000 + i % 120);
            record(user, "model");
            if (i % 53 == 0) {
                var snapshot = memory.summary(null, null);
                assertThat(snapshot.started()).isEqualTo(snapshot.active() + snapshot.finished());
                assertThat(memory.history(user).entries()).hasSizeLessThanOrEqualTo(100);
            }
        });
        assertThat(memory.summary(null, null).active()).isZero();
        assertThat(memory.summary(null, "model").finished()).isEqualTo(24000);
        assertThat(memory.history(null).evicted()).isEqualTo(23000);
        assertThat(memory.userIds(null, "", 4096)).hasSize(120);
        int retained = 0;
        for (var id : memory.userIds(null, "", 4096)) {
            var history = memory.history(id);
            retained += history.entries().size();
            assertThat(history.entries().size() + history.evicted()).isEqualTo(200);
            assertThat(memory.summary(id, "model").finished()).isEqualTo(200);
        }
        assertThat(retained).isEqualTo(10000);
    }

    @Test void capsDoNotAlterExecutionOrEvictEstablishedDimensions() {
        for (int i = 0; i < 4096; i++)
            for (int n = 0; n < 4; n++) record(Integer.toString(1000 + i), "model-" + ((i + n) % 1024));
        record("1001", "model");
        record("9999", "model-0");
        var global = page(ADMIN, "scope", "global");
        assertThat(global.summary().finished()).isEqualTo(16386);
        assertThat(global.summary().unattributed()).isOne();
        assertThat(global.coverage().missedPairs()).isOne();
        assertThat(global.coverage().missedUsers()).isOne();
        assertThat(memory.summary(null, "model-0").finished()).isEqualTo(17);
        assertThat(page(ME).summary().finished()).isEqualTo(5);
        assertThat(page(ME, "model", "model").summary()).isNull();
        var uncovered = page(user("9999", false, "chat.use"));
        assertThat(uncovered.coverage().missingUser()).isTrue();
        assertThat(uncovered.summary()).isNull();
        assertThatThrownBy(() -> memory.checkFirstJoin("9999")).isInstanceOf(ServerException.class);
        assertThatCode(() -> memory.checkFirstJoin("brandnew")).doesNotThrowAnyException();
    }
}
