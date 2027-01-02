package com.xa.mass.serverboot;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.xa.mass.server.task.call.TaskRpcStreamService;
import com.xa.mass.worker.javase.Consumption;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost;
import com.xa.mass.worker.javase.SupplyDefinitions;
import com.xa.mass.workerdelivery.json.Jsons;
import io.lettuce.core.RedisClient;
import io.lettuce.core.ScanArgs;
import io.lettuce.core.ScanCursor;
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;

import static com.xa.mass.worker.javase.ManagedBuiltInChatHost.Operation.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.*;

/** Real HTTP, PostgreSQL, Redis, scheduling, installed Workers and receipts. Only the model is simulated. */
@Tag("shared-text-workers")
class SharedTextWorkersTest {
    private static final String M = "anthropic_messages", R = "openai_responses";
    private final String scope = "test_shared_text_" + UUID.randomUUID().toString().replace("-","");
    private final String redis = System.getenv().getOrDefault("XA_MASS_REDIS_URL", "redis://127.0.0.1:6379/15");
    private final int size = Integer.getInteger("xa.mass.test.textCapacity", 1);
    private final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    private final AtomicInteger active = new AtomicInteger(), peak = new AtomicInteger();
    private final Queue<String> arrivals = new ConcurrentLinkedQueue<>();
    private volatile CountDownLatch gate;
    private String key, url;
    private volatile boolean cancel, reject;
    private final CountDownLatch upstreamClosed = new CountDownLatch(1);
    private final AtomicInteger validPro = new AtomicInteger();
    private final AtomicInteger invalid = new AtomicInteger();
    private TaskRpcStreamService streams;
    private ManagedBuiltInChatHost host;

    @Test @Timeout(150)
    void sharedCapacity(@TempDir Path root) throws Exception {
        assertThat(size).isIn(1, 100);
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1",0), 160);
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            upstream.setExecutor(threads);
            upstream.createContext("/", this::generate);
            upstream.start();
            try (var runtime = start(root)) {
                configure(runtime, "http://127.0.0.1:" + upstream.getAddress().getPort());
                streams = runtime.getBean(TaskRpcStreamService.class);
                if (size == 1) {
                    String id = success(post(M,"flash"));
                    assertThat(success(post(R,"flash"))).isEqualTo(id);
                    assertThat(success(post(M,"flash"))).isEqualTo(id);
                    for (String first : List.of(M,R)) {
                        String second = first.equals(M) ? R : M;
                        arrivals.clear();
                        gate = new CountDownLatch(1);
                        var held = post(first,"flash");
                        await(() -> arrivals.size() == 1);
                        var waiting = post(second,"flash");
                        await(() -> streams.snapshot().get("active") == 2);
                        assertThat(arrivals).containsExactly(first);
                        gate.countDown();
                        assertThat(success(held)).isEqualTo(id);
                        assertThat(success(waiting)).isEqualTo(id);
                        assertThat(arrivals).containsExactly(first,second);
                    }
                }
                Set<String> installed = null;
                for (int messages : size == 1 ? new int[]{1} : new int[]{100,0,50,80}) {
                    var used = wave(messages);
                    if (installed == null) installed = used;
                    else assertThat(used).isEqualTo(installed);
                }
                if (size == 1) {
                    releaseAfterCancelAndError();
                    exclusivePairs();
                }
                await(() -> streams.snapshot().get("active") == 0);
                assertThat(invalid.get()).as("wrong credential, model or endpoint").isZero();
                assertThat(streams.snapshot()).containsEntry("rejectedSessions",0L).containsEntry("queuedBytes",0L);
            } finally { upstream.stop(0); }
        }
    }

    private ConfigurableApplicationContext start(Path root) throws Exception {
        var ports = ScenarioPorts.allocate();
        var dir = Path.of(System.getProperty("xa.mass.repository.root"),"xa-llm/deployment");
        var master = root.resolve("key");
        Files.write(master, new java.security.SecureRandom().generateSeed(32));
        Files.setPosixFilePermissions(master,java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        var app = new SpringApplication(ServerBootConfiguration.class);
        app.setRegisterShutdownHook(false);
        url = "http://127.0.0.1:" + ports.http() + "/api/v1/llm/v1/";
        var yaml = new org.yaml.snakeyaml.Yaml();
        Map<String,Object> overlay = yaml.load(Files.readString(dir.resolve("runtime.yaml")));
        Map<?,?> section = overlay;
        for (String name : List.of("xa","mass","worker-assembly","target-pools","pools","chat-model-target"))
            section = (Map<?,?>) section.get(name);
        @SuppressWarnings("unchecked")
        var dimensions = (List<Object>) section.get("dimensions");
        Map.of("apiProvider","llm.qualifiedApiProvider","host","llm.hostKey","provider","llm.providerId")
                .forEach((name,property) -> dimensions.add(Map.of("name",name,"source","worker","property-key",property,"required",true)));
        var file = Files.writeString(root.resolve("test.yaml"),yaml.dump(overlay));
        return app.run("--spring.profiles.active=consumer","--xa.mass.scenarios.messages.enabled=false",
                "--xa.mass.scenarios.batch-checks.enabled=false","--server.port="+ports.http(),"--xa-local-preview-port="+ports.http(), "--logging.level.root=ERROR",
                "--spring.config.additional-location="+file.toUri(),
                "--xa.mass.redis.url="+redis,"--xa.mass.redis.scope="+scope,
                "--xa.mass.worker-delivery.adapter.instances.runtime-websocket.listen-port="+ports.adapter(),
                "--xa.mass.worker-assembly.group-config-json="+Files.readString(dir.resolve("worker-groups.json")),
                "--XA_LLM_WORKER_WSS=ws://127.0.0.1:" + ports.adapter() + "/api/v1/worker-delivery/websocket",
                "--xa.mass.worker-provider.group-id=",
                "--xa.mass.kernel-pacer.execution-lease-by-group.chat-workers=60s",
                "--xa.mass.scenarios.llm.candidate-count="+Math.max(3,size),
                "--xa.mass.scenarios.llm.max-active-sessions="+(size+1),
                "--xa.mass.scenarios.llm.managed-supply.enabled=true",
                "--xa.mass.scenarios.llm.managed-supply.host-key=shared",
                "--xa.mass.scenarios.llm.managed-supply.upstream-access=private-http",
                "--xa.mass.scenarios.llm.encryption.key-file="+master,
                "--xa.mass.scenarios.llm.definitions.enabled=true", "--xa.mass.scenarios.llm.consumption.enabled=true");
    }

    private void configure(ConfigurableApplicationContext runtime, String base) {
        var d = runtime.getBean(SupplyDefinitions.class);
        var c = runtime.getBean(Consumption.class);
        d.change(SupplyDefinitions.Kind.MAKER, Map.of("operation","create","id","lab","revision",d.read().revision(),"displayName","Lab"));
        for (String model : List.of("flash","pro"))
            d.change(SupplyDefinitions.Kind.MODEL, Map.of("operation","create","id",model,"revision",d.read().revision(),"modelProvider","lab"));
        d.change(SupplyDefinitions.Kind.CHANNEL, Map.of("operation","create","id","direct","revision",d.read().revision(),
                "displayName","Shared","protocols",Map.of(M,definition("messages"),R,definition("responses"))));
        grant(c,Map.of("group",Map.of("id","group","name","Test","revision",0L,"description","",
                "recommended",false,"enabled",true,"userConcurrency",128L,"defaults",Map.of(),
                "channels",Map.of("direct",Map.of("scope","all")))));
        grant(c,Map.of("userId","1000","groupId","group"));
        key = c.issue("1000",null,Map.of("name","test","authorization",c.access("1000").authorization(),
                "maxConcurrency",128L,"assignments",Map.of("lab","direct"))).token();
        host = runtime.getBean(ManagedBuiltInChatHost.class);
        host.apply(REFERENCE,null,Map.of("revision",0L,"id","local","definitionId","direct","definitionRevision",1L,
                "endpoints",Map.of(M,base+"/v1/messages",R,base+"/responses")),d);
        host.apply(CREATE,null,Map.of("revision",1L,"id","a","apiProvider","local","apiKey","fixture","maxParallel",(long)size));
        host.apply(ENABLE,"a",Map.of("revision",2L));
    }

    private static Map<String,Object> definition(String prefix) {
        return Map.of("addressMode","host","authentication","bearer","modelMapping",
                Map.of("flash",prefix+"/flash","pro",prefix+"/pro"));
    }

    private static void grant(Consumption c, Map<String,Object> change) {
        var request = new HashMap<>(change);
        request.put("revision",c.policy().revision());
        request.put("definitionRevision",c.policy().definitionRevision());
        request.put("confirmation",c.change(request,false).confirmation());
        c.change(request,true);
    }

    private CompletableFuture<HttpResponse<String>> post(String protocol, String model) {
        return client.sendAsync(request(protocol,model), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest request(String protocol,String model) {
        boolean responses = protocol.equals(R);
        var body = responses ? Map.of("model",model,"stream",true,"store",false,"input","hello")
                : Map.of("model",model,"stream",true,"messages",List.of(Map.of("role","user","content","hello")),"max_tokens",16);
        return HttpRequest.newBuilder(URI.create(url+(responses ? "responses" : "messages")))
                .header("Content-Type","application/json").header("Authorization","Bearer "+key)
                .header("anthropic-version","2023-06-01").timeout(Duration.ofSeconds(30))
                .POST(HttpRequest.BodyPublishers.ofString(Jsons.toJson(body))).build();
    }

    private String success(CompletableFuture<HttpResponse<String>> future) throws Exception {
        var response = future.get(30,SECONDS);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(response.body()).contains("fixture-output").contains(response.uri().getPath().endsWith("messages") ? "message_stop" : "response.completed");
        return response.headers().firstValue("X-XA-Worker-Id").orElseThrow();
    }

    private Set<String> wave(int messages) throws Exception {
        gate = new CountDownLatch(1);
        arrivals.clear();
        var work = new ArrayList<CompletableFuture<HttpResponse<String>>>();
        try {
            for (int i=0; i<size; i++) work.add(post(i<messages ? M : R,"flash"));
            await(() -> active.get() == size);
            assertThat(Collections.frequency(arrivals,M)).isEqualTo(messages);
            assertThat(Collections.frequency(arrivals,R)).isEqualTo(size-messages);
            var extra = post(R,"flash");
            await(() -> streams.snapshot().get("active") == size+1);
            var timeout = extra.get(10,SECONDS);
            unbound(timeout);
            assertThat(arrivals).hasSize(size);
        } finally { gate.countDown(); }
        var ids = new HashSet<String>();
        for (var call : work) ids.add(success(call));
        assertThat(ids).hasSize(size);
        assertThat(peak.get()).isEqualTo(size);
        System.out.printf("Messages=%d Responses=%d distinctWorkers=%d peak=%d extra=unbound%n",
                messages,size-messages,ids.size(),peak.get());
        return ids;
    }

    private void unbound(HttpResponse<String> response) throws Exception {
        var id = response.headers().firstValue("X-XA-Message-Id").orElseThrow();
        var path = URI.create(url).resolve("../usage?scope=global&messageId="+id);
        var usage = client.send(HttpRequest.newBuilder(path).header("Authorization","Bearer xak_dev_1000").build(),
                HttpResponse.BodyHandlers.ofString());
        var rows = (List<?>) Jsons.parseObject(usage.body()).get("recent");
        assertThat(rows).hasSize(1);
        var record = (Map<?,?>)rows.getFirst();
        System.out.printf("Waiting request status=%d submitted=%s reason=%s durationMs=%s%n",
                response.statusCode(),record.get("submitted"),record.get("reason"),record.get("durationMs"));
        assertThat(record.get("submitted")).isEqualTo(true);
        assertThat(record.get("workerId")).isNull();
        assertThat(record.get("receiptVerified")).isEqualTo(false);
        assertThat(record.get("terminalWritten")).isEqualTo(false);
        // Both the Item TTL and the binding window are 5 s. Observe which
        // terminal won, but never accept an early failure, a bind or a debit.
        assertThat(((Number)record.get("durationMs")).longValue()).isBetween(4950L, 9000L);
        if ("binding".equals(record.get("reason"))) {
            assertThat(record.get("outcome")).isEqualTo("timeout");
            assertThat(response.statusCode()).isEqualTo(504);
        } else {
            assertThat(record.get("reason")).isEqualTo("execution");
            assertThat(record.get("outcome")).isEqualTo("execution_error");
            assertThat(response.statusCode()).isEqualTo(502);
        }
        assertThat(record.get("upstreamStatus")).isNull();
        var history = URI.create(url).resolve("../usage/history?scope=global&messageId="+id);
        List<?> stored;
        long end = System.nanoTime()+SECONDS.toNanos(4);
        do {
            var remote = client.send(HttpRequest.newBuilder(history).header("Authorization","Bearer xak_dev_1000").build(),
                    HttpResponse.BodyHandlers.ofString());
            stored = (List<?>)Jsons.parseObject(remote.body()).get("rows");
            if (stored.isEmpty()) Thread.sleep(25);
        } while (stored.isEmpty() && System.nanoTime()<end);
        assertThat(stored).hasSize(1);
        assertThat(((Map<?,?>)stored.getFirst()).get("debitedPoints")).isEqualTo("0");
    }

    private void releaseAfterCancelAndError() throws Exception {
        arrivals.clear();
        cancel = true;
        var reply = client.send(request(M,"flash"),HttpResponse.BodyHandlers.ofInputStream());
        try (var stream = reply.body()) {
            assertThat(reply.statusCode()).isEqualTo(200);
            assertThat(stream.read()).isNotNegative();
        }
        assertThat(upstreamClosed.await(5,SECONDS)).as("Worker must close the model connection").isTrue();
        cancel = false;
        String worker = success(post(R,"flash"));
        assertThat(reply.headers().firstValue("X-XA-Worker-Id")).contains(worker);
        reject = true;
        assertThat(post(R,"flash").get(8,SECONDS).statusCode()).isEqualTo(429);
        reject = false;
        assertThat(success(post(M,"flash"))).isEqualTo(worker);
        assertThat(arrivals).containsExactly(M,R,R,M);
    }

    private void change(ManagedBuiltInChatHost.Operation op, String instance, Map<String,Object> input) {
        var body = new HashMap<>(input);
        body.put("revision",host.view().revision());
        host.apply(op, instance, body);
    }

    private void exclusivePairs() throws Exception {
        change(DISABLE,"a",Map.of());
        await(() -> host.view().providers().get("a").state().equals("disabled"));
        change(CONFIGURE,"a",Map.of("modelsByProtocol", Map.of(M,List.of("flash","pro"),R,List.of("flash"))));
        change(ENABLE,"a",Map.of());
        for (var id : List.of("b","c")) {
            var scope = id.equals("b") ? Map.of(R,List.of("pro")) : Map.of(M,List.of("flash"));
            change(CREATE,id,Map.of("id",id,"apiProvider","local","apiKey","fixture-"+id,"maxParallel",1L,"modelsByProtocol",scope));
            change(ENABLE,id,Map.of());
        }
        var a = success(post(M,"pro"));
        var b = success(post(R,"pro"));
        assertThat(b).isNotEqualTo(a);
        assertThat(success(post(R,"flash"))).isEqualTo(a);
        // Keep A occupied with its only Responses model. The idle B is
        // Responses-only and the idle C is the sole eligible Messages peer.
        gate = new CountDownLatch(1);
        var held = post(R,"flash");
        try {
            await(() -> active.get() == 1);
            var alternate = post(M,"flash");
            await(() -> active.get() == 2);
            gate.countDown();
            assertThat(success(held)).isEqualTo(a);
            assertThat(success(alternate)).isNotIn(a,b);
        } finally { gate.countDown(); }
        change(DISABLE,"b",Map.of());
        await(() -> host.view().providers().get("b").state().equals("disabled"));
        unbound(post(R,"pro").get(9,SECONDS));
        assertThat(validPro.get()).isOne();
        assertThat(success(post(M,"pro"))).isEqualTo(a);
    }

    private void generate(HttpExchange exchange) throws IOException {
        boolean responses = exchange.getRequestURI().getPath().equals("/responses");
        String prefix = responses ? "responses" : "messages";
        var body = Jsons.parseObject(new String(exchange.getRequestBody().readAllBytes(), UTF_8));
        var auth = exchange.getRequestHeaders().getFirst("Authorization");
        boolean pro = (prefix+"/pro").equals(body.get("model"));
        boolean allowed = switch (Objects.toString(auth,"")) {
            case "Bearer fixture" -> !(pro && responses);
            case "Bearer fixture-b" -> pro && responses;
            case "Bearer fixture-c" -> !pro && !responses;
            default -> false;
        };
        if (!allowed || !pro && !(prefix+"/flash").equals(body.get("model"))) {
            invalid.incrementAndGet();
            exchange.sendResponseHeaders(403,-1);
            exchange.close();
            return;
        }
        if (pro && responses) validPro.incrementAndGet();
        arrivals.add(responses ? R : M);
        peak.accumulateAndGet(active.incrementAndGet(),Math::max);
        try (exchange) {
            var pause = gate;
            if (pause != null && !pause.await(20,SECONDS)) throw new IOException("Unreleased model call");
            if (reject) {
                exchange.sendResponseHeaders(429,-1);
                return;
            }
            exchange.getResponseHeaders().add("Content-Type","text/event-stream");
            exchange.sendResponseHeaders(200,0);
            var out = exchange.getResponseBody();
            var usage = Map.of("input_tokens",2,"output_tokens",1);
            if (responses) {
                emit(out,"response.created", Map.of("sequence_number",0,"response",Map.of("id","r","status","in_progress")));
                var item = Map.of("id","m","type","message","role","assistant");
                emit(out,"response.output_item.added",Map.of("sequence_number",1,"output_index",0,"item",item));
                emit(out,"response.output_text.delta",Map.of("sequence_number",2,"output_index",0,"item_id","m",
                        "content_index",0,"delta","fixture-output"));
                emit(out,"response.output_item.done",Map.of("sequence_number",3,"output_index",0,"item",item));
                emit(out,"response.completed", Map.of("sequence_number",4,"response",Map.of("id","r","status","completed",
                        "model",body.get("model"),"output",List.of(item),"usage",usage)));
            } else {
                emit(out,"message_start",Map.of("message",Map.of("id","m","role","assistant","model","flash",
                        "type","message","content",List.of(),"usage",usage)));
                emit(out,"content_block_start",Map.of("index",0,"content_block",Map.of("type","text","text","")));
                if (cancel) {
                    try {
                        long end = System.nanoTime()+SECONDS.toNanos(7);
                        while (System.nanoTime() < end) {
                            emit(out,"content_block_delta",Map.of("index",0,"delta",Map.of("type","text_delta","text","x".repeat(4096))));
                            Thread.sleep(10);
                        }
                    } catch (IOException closed) { upstreamClosed.countDown(); }
                    return;
                }
                emit(out,"content_block_delta",Map.of("index",0,"delta",Map.of("type","text_delta","text","fixture-output")));
                emit(out,"content_block_stop",Map.of("index",0));
                emit(out,"message_delta",Map.of("delta",Map.of("stop_reason","end_turn"),"usage",Map.of("output_tokens",1)));
                emit(out,"message_stop",Map.of());
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally { active.decrementAndGet(); }
    }

    private static void emit(OutputStream out, String type, Map<String,Object> fields) throws IOException {
        var event = new HashMap<>(fields);
        event.put("type",type);
        out.write(("event: "+type+"\ndata: "+Jsons.toJson(event)+"\n\n").getBytes(UTF_8));
        out.flush();
    }

    private void await(BooleanSupplier condition) throws InterruptedException {
        long end = System.nanoTime()+SECONDS.toNanos(8);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > end)
                fail("model requests="+arrivals.size()+" active="+active+" streams="+streams.snapshot());
            Thread.sleep(5);
        }
    }

    @AfterEach void cleanup() {
        client.close();
        var redisClient = RedisClient.create(redis);
        try (var connection = redisClient.connect()) {
            ScanCursor cursor = ScanCursor.INITIAL;
            do {
                var page = connection.sync().scan(cursor, ScanArgs.Builder.matches("xa_mass:" + scope + ":*").limit(1000));
                if (!page.getKeys().isEmpty()) connection.sync().unlink(page.getKeys().toArray(String[]::new));
                cursor = page;
            } while (!cursor.isFinished());
        } finally { redisClient.shutdown(); }
    }
}
