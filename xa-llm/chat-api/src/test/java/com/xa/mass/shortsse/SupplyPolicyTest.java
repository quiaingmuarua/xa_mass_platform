package com.xa.mass.shortsse;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.xa.mass.server.project.TargetPoolAdmissionService;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.user.UserDirectory;
import com.xa.mass.server.worker.resource.WorkerPropertyQuery;
import com.xa.mass.server.worker.resource.WorkerResourceCommandService;
import com.xa.mass.shortsse.ProviderQuotaSource.*;
import com.xa.mass.worker.javase.OfficialQuotas;
import com.xa.mass.worker.javase.QuotaSettings;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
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
    final java.util.function.Function<SupplyPolicy.Binding, ProviderQuotaSource> source = Local::new;
    int written;
    boolean partial;
    String owner = "supplier";
    WorkerPropertyQuery.Selection current() { return new WorkerPropertyQuery.Selection(new TreeMap<>(ids), true, owner); }

    void setup(int n) throws Exception {
        binding = new SupplyPolicy.Binding("lab", "seat", false, owner, temp.resolve("quota.json"));
        policy = new SupplyPolicy(true, false, Duration.ofSeconds(1), null, List.of(binding), List.of());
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
        controls = new InstanceCooldowns(targets, query, commands, clock, policy, source, new OfficialQuotas(null));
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
            assertThat(policy.decide(source.apply(binding).read()).keep(8)).isEqualTo(row[3]);
        }
        var single = new SupplyPolicy.Decision(25, "weekly");
        assertThat(single.keep(1)).isOne();
        assertThat(single.keep(10)).isEqualTo(3);
        assertThat(policy.decide(new Quota(clock.instant(), null, new Balance(BigDecimal.ONE, null))).percent()).isEqualTo(100);
        var custom = new SupplyPolicy(true, false, Duration.ofSeconds(1), List.of(new SupplyPolicy.Threshold(40, 80)), List.of(binding), List.of());
        quota(30, 50, 90);
        assertThat(custom.decide(source.apply(binding).read()).keep(10)).isEqualTo(8);
        assertThatThrownBy(() -> new SupplyPolicy(true, false, Duration.ofMinutes(1), null, List.of(binding, binding), List.of()))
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
        controls = new InstanceCooldowns(targets, query, commands, clock, policy, source, new OfficialQuotas(null));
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
        controls = new InstanceCooldowns(targets, query, commands, clock, policy, source, new OfficialQuotas(null));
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
        var loop = new InstanceCooldowns(targets, query, commands, clock, policy, input -> () -> {
            tick.countDown();
            return source.apply(input).read();
        }, new OfficialQuotas(null));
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
        policy = new SupplyPolicy(true, false, Duration.ofSeconds(1), null, List.of(absent, binding), List.of());
        controls = new InstanceCooldowns(targets, query, commands, clock, policy, source, new OfficialQuotas(null));
        controls.check();
        assertThat(controls.protection(absent.identity(), current(), time.get(), 0).status()).isEqualTo("unknown");
        assertThat(cold()).isEqualTo(6);
        assertThat(view().targetCapacity()).isEqualTo(2);
        assertThat(view().reason()).isEqualTo("5h");
    }

    @Test void explicitStatusWinsWithoutInventingAmounts() throws Exception {
        setup(8);
        var rounded = new Window("5h",BigDecimal.ZERO,BigDecimal.valueOf(100),null);
        assertThat(policy.decide(new Quota(clock.instant(),List.of(rounded),null,true,List.of(),List.of()))
                .keep(8)).isEqualTo(2);
        var low = new Window("monthly", BigDecimal.TEN, BigDecimal.valueOf(100), null);
        assertThat(policy.decide(new Quota(clock.instant(),List.of(low),null,false,List.of(),List.of("monthly")))
                .keep(8)).isZero();
        assertThat(policy.decide(new Quota(clock.instant(),List.of(),new Balance(BigDecimal.ONE,null),
                false,List.of(),List.of())).keep(8)).isZero();
        assertThat(policy.decide(new Quota(clock.instant(),List.of(),new Balance(new BigDecimal("0.50"),BigDecimal.TEN),
                true,List.of(),List.of())).keep(8)).isEqualTo(2);
    }

    @Test void fourSlowCallsCannotStarveFileReadsOrDropRemainingInstances() throws Exception {
        setup(200);
        var official = mock(OfficialQuotas.class);
        when(official.allowed()).thenReturn(true);
        var reads = new AtomicInteger();
        var active = new AtomicInteger();
        var peak = new AtomicInteger();
        var first = new CountDownLatch(4);
        var pause = new CountDownLatch(1);
        var all = new CountDownLatch(9);
        var readers = new LinkedHashMap<InstanceCooldownController.Instance,OfficialQuotas.Reader>();
        for(int i=0;i<9;i++) {
            var r = mock(OfficialQuotas.Reader.class);
            when(r.current()).thenReturn(true);
            when(r.settings()).thenReturn(new QuotaSettings("observe",null,null));
            when(r.read()).thenAnswer(invocation -> {
                peak.accumulateAndGet(active.incrementAndGet(), Math::max);
                reads.incrementAndGet();
                first.countDown();
                try {
                    assertThat(pause.await(5, TimeUnit.SECONDS)).isTrue();
                    return new Quota(clock.instant(),null,new Balance(BigDecimal.ZERO,null));
                } finally { active.decrementAndGet(); all.countDown(); }
            });
            readers.put(new InstanceCooldownController.Instance("host","p"+i,true),r);
        }
        when(official.readers()).thenReturn(readers);
        var file = new CountDownLatch(1);
        var mixed = new SupplyPolicy(true,true,Duration.ofMinutes(1),null,List.of(binding), List.of());
        controls = new InstanceCooldowns(targets,query,commands,clock,mixed, input -> () -> {
            file.countDown();
            return source.apply(input).read();
        },official);
        controls.start();
        try {
            assertThat(first.await(3,TimeUnit.SECONDS)).isTrue();
            assertThat(file.await(3,TimeUnit.SECONDS)).isTrue();
            assertThat(reads.get()).isEqualTo(4);
            pause.countDown();
            assertThat(all.await(3,TimeUnit.SECONDS)).isTrue();
        } finally { pause.countDown(); controls.stop(); }
        assertThat(peak.get()).isEqualTo(4);
        assertThat(reads.get()).isEqualTo(9);
        verifyNoInteractions(query,commands);
    }

    @Test void aLateOfficialResponseCannotCoolAReplacement() throws Exception {
        setup(200);
        var reader = mock(OfficialQuotas.Reader.class);
        var current = new java.util.concurrent.atomic.AtomicBoolean(true);
        when(reader.current()).thenAnswer(i -> current.get());
        when(reader.settings()).thenReturn(new QuotaSettings("protect",null,null));
        var done = new CountDownLatch(1);
        when(reader.read()).thenAnswer(i -> {
            current.set(false);
            done.countDown();
            return new Quota(clock.instant(),null,new Balance(BigDecimal.ZERO,null));
        });
        var official = mock(OfficialQuotas.class);
        when(official.allowed()).thenReturn(true);
        when(official.readers()).thenReturn(Map.of(new InstanceCooldownController.Instance("host","p",true),reader));
        controls = new InstanceCooldowns(targets,query,commands,clock,
                new SupplyPolicy(true,true,Duration.ofMinutes(1),null,List.of(), List.of()),source,official);
        controls.start();
        try { assertThat(done.await(3,TimeUnit.SECONDS)).isTrue(); }
        finally { controls.stop(); }
        verify(reader).read();
        verifyNoInteractions(query, commands);
    }

    @Test void observerCannotSeeQuotaAndMissingPoolFailsOnlyWhenEnabled() throws Exception {
        setup(8);
        controls.check();
        var api = new InstanceCooldownController(controls);
        for (String role : List.of("full","admin","observer")) {
            var caller = TaskCaller.fromDirectory(new UserDirectory.User("reader", "Test", role, List.of("chat")),
                    new UserDirectory.Role(role, "Test", role.equals("full") ? List.of("chat.use","runtime.view","platform.manage") : List.of("chat.use","runtime.view"), "own", "all", "/llm"));
            var req = new MockHttpServletRequest();
            req.setContent("""
                    {"hostKey":"lab","providerId":"seat","builtIn":false}
                    """.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            var view = api.observe(caller, req, new MockHttpServletResponse());
            assertThat(view.protection() != null).isEqualTo(role.equals("full"));
        }
        reset(targets);
        assertThatThrownBy(() -> new InstanceCooldowns(targets, query, commands, clock, policy, source, new OfficialQuotas(null)))
                .isInstanceOf(IllegalArgumentException.class);
        var disabled = new InstanceCooldowns(targets, query, commands, clock, null, source, new OfficialQuotas(null));
        disabled.start();
        assertThat(disabled.isRunning()).isFalse();
    }
}
