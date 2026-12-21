package com.xa.mass.shortsse;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.xa.mass.server.project.TargetPoolAdmissionService;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.user.UserDirectory;
import com.xa.mass.server.worker.resource.WorkerPropertyQuery;
import com.xa.mass.server.worker.resource.WorkerResourceCommandService;
import com.xa.mass.shortsse.ProviderQuotaSource.*;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class SupplyPolicyTest {
    @TempDir Path temp;
    final AtomicLong time = new AtomicLong(100_000);
    final Clock clock = new Clock() {
        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId z) { return this; }
        public Instant instant() { return Instant.ofEpochMilli(time.get()); }
    };
    final Map<String, Long> ids = new TreeMap<>();
    final TargetPoolAdmissionService targets = mock(TargetPoolAdmissionService.class);
    final WorkerPropertyQuery query = mock(WorkerPropertyQuery.class);
    final WorkerResourceCommandService commands = mock(WorkerResourceCommandService.class);
    SupplyPolicy.Binding binding;
    SupplyPolicy policy;
    InstanceCooldowns controls;
    final Local source = new Local();
    int written;
    boolean partial;
    String owner = "supplier";
    WorkerPropertyQuery.Selection current() { return new WorkerPropertyQuery.Selection(new TreeMap<>(ids), true, owner); }

    void setup(int n) throws Exception {
        binding = new SupplyPolicy.Binding("lab", "seat", false, owner, temp.resolve("quota.json"));
        policy = new SupplyPolicy(true, Duration.ofSeconds(1), null, List.of(binding));
        for (int i = 0; i < n; i++) ids.put("w" + i, 0L);
        when(targets.targetPoolForFunction("chat-workers", "worker.chat.model")).thenReturn(Optional.of(
                new TargetPoolAdmissionService.TargetPool("chat-model-target", List.of(), "llm.cooldownUntil")));
        when(query.observe(anyString(), isNull(), anyMap(), anyString(), anyString())).thenAnswer(i -> current());
        when(commands.patchSelection(eq("chat-workers"), anyList(), eq("llm.cooldownUntil"), any()))
                .thenAnswer(i -> {
                    List<String> batch = i.getArgument(1);
                    Long value = i.getArgument(3);
                    assertThat(batch).hasSizeBetween(1, 100);
                    int changed = 0;
                    for (var id : batch) if (!Objects.equals(ids.put(id, value == null ? 0L : value), value)) changed++;
                    written += batch.size();
                    return new WorkerResourceCommandService.PatchReport(changed, batch.size()-changed, 0,
                            partial ? batch.size() : 0);
                });
        controls = new InstanceCooldowns(targets, query, commands, clock, policy, source);
        quota(100, 100, 100);
    }

    void quota(int shortTerm, int week, int balance) throws Exception {
        Files.writeString(binding.quotaFile(), """
            {"schemaVersion":1,"hostKey":"lab","providerId":"seat","observedAt":"%s",
             "windows":[{"id":"5h","remaining":%d,"limit":100,"resetAt":"2030-01-01T00:00:00Z"},
                        {"id":"weekly","remaining":%d,"limit":100}],
             "balance":{"remaining":%d,"reference":100}}
            """.formatted(clock.instant(), shortTerm, week, balance));
    }

    long cold() { return ids.values().stream().filter(t -> t > time.get()).count(); }

    InstanceCooldownController.Protection view() {
        return controls.protection(binding.identity(), current(), time.get(), (int)cold());
    }

    @Test void strictestSignalAndRounding() throws Exception {
        setup(8);
        for (int[] row : new int[][]{{21,100,100,8}, {20,50,100,4}, {50,5,100,2}, {100,100,0,0}, {0,1,2,0}}) {
            quota(row[0], row[1], row[2]);
            assertThat(policy.decide(source.read(binding)).keep(8)).isEqualTo(row[3]);
        }
        var single = new SupplyPolicy.Decision(25, "weekly");
        assertThat(single.keep(1)).isOne();
        assertThat(single.keep(10)).isEqualTo(3);
        assertThat(policy.decide(new Quota(clock.instant(), null, new Balance(BigDecimal.ONE, null))).percent()).isEqualTo(100);
        var custom = new SupplyPolicy(true, Duration.ofSeconds(1), List.of(new SupplyPolicy.Threshold(40, 80)), List.of(binding));
        quota(30, 50, 90);
        assertThat(custom.decide(source.read(binding)).keep(10)).isEqualTo(8);
        assertThatThrownBy(() -> new SupplyPolicy(true, Duration.ofMinutes(1), null, List.of(binding, binding)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void invalidOrOldObservationsCannotWriteOrRenew() throws Exception {
        setup(4);
        quota(0, 25, 70);
        String valid = Files.readString(binding.quotaFile());
        for (String damaged : List.of("{}", valid.replace("lab", "wrong"), valid.replace("weekly", "5h"),
                valid.replace("100", "-1"), " ".repeat(65537), valid.replace("5h", "balance"),
                valid.replace("schemaVersion", "unknown"), valid.replace("seat", "x"), valid + "{}")) {
            Files.writeString(binding.quotaFile(), damaged);
            controls.check();
            assertThat(view().status()).isEqualTo("unknown");
        }
        verifyNoInteractions(query, commands);
        Files.writeString(binding.quotaFile(), valid);
        controls.check();
        assertThat(cold()).isEqualTo(4);
        time.addAndGet(2000);
        controls.check();
        assertThat(view().status()).isEqualTo("stale");
        time.addAndGet(1001);
        Files.delete(binding.quotaFile());
        controls.check();
        assertThat(view().status()).isEqualTo("unknown");
        assertThat(cold()).isZero();
        assertThat(written).isEqualTo(4);
    }

    @Test void noHealthyScansAndOnlyTheBoundSupplierIsProtected() throws Exception {
        setup(200);
        controls.check();
        assertThat(view().status()).isEqualTo("normal");
        verifyNoInteractions(query, commands);
        quota(0, 90, 50);
        owner = "different";
        controls.check();
        verifyNoInteractions(commands);
        assertThat(view().quota()).isNull();
        owner = "supplier";
        partial = true;
        controls.check();
        assertThat(view().status()).isEqualTo("partial");
        assertThat(view().unconfirmed()).isEqualTo(200);
        assertThat(cold()).isEqualTo(200);
        time.addAndGet(1000);
        partial = false;
        controls.check();
        assertThat(written).isEqualTo(400);
        assertThat(view().status()).isEqualTo("exhausted");
        ids.put("new", 0L);
        controls.check();
        assertThat(cold()).isEqualTo(201);
        assertThat(written).isEqualTo(401);
        quota(80, 60, 20);
        controls.check();
        assertThat(view().status()).isEqualTo("recovering");
        time.addAndGet(3100);
        quota(80, 60, 20);
        controls.check();
        assertThat(cold()).isEqualTo(100);
    }

    @Test void manualLimitsCountTowardTargetAndCannotBeRenewedAfterRestart() throws Exception {
        setup(8);
        ids.put("w7", 500_000L);
        quota(20, 75, 80);
        controls.check();
        assertThat(written).isEqualTo(3);
        assertThat(cold()).isEqualTo(4);
        controls = new InstanceCooldowns(targets, query, commands, clock, policy, source);
        time.addAndGet(1000);
        controls.check();
        assertThat(written).isEqualTo(3);
        quota(100, 100, 100);
        controls.check();
        time.addAndGet(2050);
        assertThat(cold()).isOne();
        assertThat(ids.get("w7")).isEqualTo(500_000L);
    }

    @Test void aManualWriteWhileCollectingEvidenceFencesTheOlderAutomaticPlan() throws Exception {
        setup(8);
        quota(0, 75, 80);
        var instance = binding.identity();
        var stamp = InstanceCooldowns.selection(instance, current());
        // The background lookup has already read all zeroes when the manual action completes.
        when(query.observe(anyString(), isNull(), anyMap(), anyString(), anyString()))
                .thenAnswer(i -> {
                    var stale = current();
                    controls.change(instance, stamp, 105_000L);
                    return stale;
                }).thenAnswer(i -> current());
        controls.check();
        assertThat(ids.values()).containsOnly(105_000L);
        assertThat(written).isEqualTo(8);
        controls.change(instance, stamp, null);
        assertThat(cold()).isZero();
        controls = new InstanceCooldowns(targets, query, commands, clock, policy, source);
        controls.check();
        assertThat(cold()).isEqualTo(8);
    }

    @Test void olderSamplesCannotOverrideFreshOnesAndShutdownStopsPolling() throws Exception {
        setup(4);
        String old = Files.readString(binding.quotaFile());
        time.addAndGet(500);
        quota(0, 20, 30);
        controls.check();
        time.addAndGet(500);
        Files.writeString(binding.quotaFile(), old);
        controls.check();
        assertThat(view().status()).isEqualTo("stale");
        assertThat(written).isEqualTo(4);
        var tick = new java.util.concurrent.CountDownLatch(1);
        var loop = new InstanceCooldowns(targets, query, commands, clock, policy, input -> {
            tick.countDown();
            return source.read(input);
        });
        loop.start();
        try {
            assertThat(tick.await(3, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        } finally { loop.stop(); }
        assertThat(loop.isRunning()).isFalse();
    }

    @Test void anUnreadableSourceDoesNotPreventChecksForOtherAccounts() throws Exception {
        setup(8);
        quota(5, 20, 100);
        var absent = new SupplyPolicy.Binding("other", "seat", false, owner, temp.resolve("no.json"));
        policy = new SupplyPolicy(true, Duration.ofSeconds(1), null, List.of(absent, binding));
        controls = new InstanceCooldowns(targets, query, commands, clock, policy, source);
        controls.check();
        assertThat(controls.protection(absent.identity(), current(), time.get(), 0).status()).isEqualTo("unknown");
        assertThat(cold()).isEqualTo(6);
        assertThat(view().targetCapacity()).isEqualTo(2);
        assertThat(view().reason()).isEqualTo("5h");
    }

    @Test void observerCannotSeeQuotaAndMissingPoolFailsOnlyWhenEnabled() throws Exception {
        setup(8);
        controls.check();
        var api = new InstanceCooldownController(controls);
        for (String role : List.of("admin","observer")) {
            var caller = TaskCaller.fromDirectory(new UserDirectory.User("reader", "Test", role, List.of("chat")),
                    new UserDirectory.Role(role, "Test", List.of("chat.use","runtime.view"), "own", "assigned", "/llm"));
            var req = new MockHttpServletRequest();
            req.setSecure(true);
            req.setContent("""
                    {"hostKey":"lab","providerId":"seat","builtIn":false}
                    """.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            var view = api.observe(caller, req, new MockHttpServletResponse());
            assertThat(view.protection() != null).isEqualTo(role.equals("admin"));
        }
        reset(targets);
        assertThatThrownBy(() -> new InstanceCooldowns(targets, query, commands, clock, policy, source))
                .isInstanceOf(IllegalArgumentException.class);
        var disabled = new InstanceCooldowns(targets, query, commands, clock, null, source);
        disabled.start();
        assertThat(disabled.isRunning()).isFalse();
    }
}
