import com.xa.mass.transport.client.WorkerTransportType;
import com.xa.mass.worker.javase.JavaWorker;
import com.xa.mass.worker.runtime.WorkerConnectionOptions;
import com.xa.mass.worker.runtime.WorkerGatewayCredential;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/** A live member of another Group with the same model property must never receive Chat work. */
class BusinessWorker {
    public static void main(String[] args) throws Exception {
        var input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        var basic = WorkerGatewayCredential.of(input.readLine(), input.readLine());
        try (var worker = JavaWorker.create(URI.create(args[0]), "example-workers", "business-proof",
                WorkerTransportType.WEBSOCKET, () -> Map.of("chat.models", "[\"qwen3-0.6b\"]"),
                List.of(), WorkerConnectionOptions.defaults().withGatewayCredential(basic))) {
            worker.start();
            input.readLine();
        }
    }
}
