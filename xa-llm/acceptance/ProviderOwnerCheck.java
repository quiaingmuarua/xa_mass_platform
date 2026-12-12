import com.xa.mass.worker.runtime.WorkerConnectionOptions;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryCodec;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryReport;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;

import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.*;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.WORKER_CONNECTION_IDENTIFY_EVENT_CODE;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.WORKER_CONNECTION_CLOSE_EVENT_CODE;

/** Isolated ingress proof. The peer may upgrade but cannot identify as the first Provider's Worker. */
class ProviderOwnerCheck {
    public static void main(String[] args) throws Exception {
        var runtime = URI.create(args[0]);
        var endpoint = URI.create(args[1]);
        String key = new String(System.in.readAllBytes(), StandardCharsets.UTF_8);
        var credential = WorkerConnectionOptions.defaults().withProviderAccessKey(key).gatewayCredential();
        credential.validateEndpointUri(runtime, endpoint);
        var closed = new CompletableFuture<Integer>();
        try (var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
            var socket = client.newWebSocketBuilder().header("Authorization", credential.authorizationHeader())
                    .buildAsync(endpoint, new WebSocket.Listener() {
                        private final StringBuilder frame = new StringBuilder();
                        private boolean rejected;
                        @Override public CompletionStage<?> onClose(WebSocket socket, int code, String reason) {
                            if (rejected && "Worker route verification failed".equals(reason)) closed.complete(code);
                            else closed.completeExceptionally(new AssertionError("Unexpected route close reason"));
                            return null;
                        }
                        @Override public void onError(WebSocket socket, Throwable error) {
                            closed.completeExceptionally(error);
                        }
                        @Override public CompletionStage<?> onText(WebSocket socket, CharSequence text, boolean last) {
                            frame.append(text);
                            if (last) {
                                var command = new WorkerDeliveryCodec().decodeDeliveryCommand(frame.toString());
                                if (rejected || command == null || command.src() != ADAPTER || command.dst() != WORKER
                                        || !WORKER_CONNECTION_CLOSE_EVENT_CODE.equals(command.messageType())
                                        || !"null".equals(command.payload())) {
                                    closed.completeExceptionally(new AssertionError("Expected identity rejection"));
                                }
                                rejected = true;
                            }
                            socket.request(1);
                            return null;
                        }
                    }).get(10, TimeUnit.SECONDS);
            try {
                var identify = DeliveryReport.create(WORKER, args[2], ADAPTER,
                        WORKER_CONNECTION_IDENTIFY_EVENT_CODE, "", "null", "");
                socket.sendText(new WorkerDeliveryCodec().encodeDeliveryReport(identify), true).join();
                if (closed.get(10, TimeUnit.SECONDS) != 1008) throw new AssertionError("Expected policy rejection");
            } finally {
                socket.abort();
            }
        }
    }
}
