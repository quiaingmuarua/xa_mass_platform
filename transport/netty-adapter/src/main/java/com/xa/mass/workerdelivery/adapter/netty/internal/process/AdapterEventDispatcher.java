package com.xa.mass.workerdelivery.adapter.netty.internal.process;

import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.ADAPTER_COMMAND_SUCCEEDED;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.ADAPTER_COMMAND_FAILED;

import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.ADAPTER;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.KERNEL;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.SERVER;

import com.xa.mass.workerdelivery.adapter.application.AdapterServiceability;
import com.xa.mass.workerdelivery.adapter.application.AdapterServiceability.InvalidPayload;
import com.xa.mass.workerdelivery.adapter.application.WorkerDeliveryAdapterErrorCode;
import com.xa.mass.workerdelivery.adapter.netty.internal.connection.WorkerConnectionMechanism;
import com.xa.mass.workerdelivery.adapter.netty.internal.connection.WorkerPropertiesObservation;
import com.xa.mass.workerdelivery.json.Jsons;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryCommand;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryReport;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/** Static local event dispatch for Adapter-targeted commands. */
public final class AdapterEventDispatcher {

    private static final Pattern PLATFORM_ADAPTER_EVENT_PATTERN =
            Pattern.compile(
                    "platform\\.adapter\\.[a-z][a-z0-9-]*"
                            + "(?:\\.[a-z][a-z0-9-]*)*"
            );

    static final String PROBE_EVENT = "platform.adapter.probe";
    static final String CLOSE_CURRENT_EVENT =
            "platform.adapter.worker-connections.close-current";
    static final String WORKER_PROPERTIES_SNAPSHOT_EVENT =
            "platform.adapter.worker-properties.snapshot";
    static final String EVENTS_SNAPSHOT_EVENT =
            "platform.adapter.events.snapshot";

    private static final System.Logger LOGGER = System.getLogger(
            AdapterEventDispatcher.class.getName()
    );

    private final String adapterId;
    private final Map<String, AdapterEventHandler> handlers;

    public static AdapterEventDispatcher defaults(
            String adapterId,
            WorkerConnectionMechanism connections
    ) {
        Objects.requireNonNull(connections, "connections");
        Map<String, AdapterEventHandler> handlers = new LinkedHashMap<>();
        handlers.put(PROBE_EVENT, payload -> {
            requireNullPayload(payload);
            return Jsons.toJson(Map.of(
                    "adapterId", adapterId,
                    "reachable", true
            ));
        });
        handlers.put(AdapterServiceability.CONNECTION_SNAPSHOT_EVENT, payload ->
                AdapterServiceability.snapshotPayload(connections.connectionStates(
                        AdapterServiceability.parseWorkerIds(payload))));
        handlers.put(CLOSE_CURRENT_EVENT, payload -> {
            Map<String, String> encoded = new LinkedHashMap<>();
            connections.closeCurrentConnections(AdapterServiceability.parseWorkerIds(payload))
                    .forEach((workerId, outcome) -> encoded.put(
                            workerId,
                            outcome.wireValue()
                    ));
            return Jsons.toJson(Map.of("outcomeByWorkerId", encoded));
        });
        handlers.put(AdapterServiceability.PROPERTIES_QUERY_EVENT, payload -> {
            try {
                var request = Jsons.parseObject(payload);
                if (request.size() != 2 || !(request.get("workerGroupId") instanceof String group)
                        || group.isBlank() || group.length() > 128
                        || !(request.get("properties") instanceof Map<?, ?> fields)
                        || fields.isEmpty() || fields.size() > 4) throw new InvalidPayload("Invalid properties query");
                var filter = new LinkedHashMap<String, String>();
                fields.forEach((key, value) -> {
                    if (!(key instanceof String name) || name.isBlank() || name.length() > 128
                            || !(value instanceof String text) || text.isBlank() || text.length() > 256)
                        throw new InvalidPayload("Invalid exact property");
                    filter.put(name, text);
                });
                return Jsons.toJson(connections.queryProperties(group, filter));
            } catch (IllegalArgumentException invalid) {
                throw new InvalidPayload("Invalid properties query");
            }
        });
        handlers.put(WORKER_PROPERTIES_SNAPSHOT_EVENT, payload -> {
            Map<String, Object> encoded = new LinkedHashMap<>();
            connections.workerProperties(AdapterServiceability.parseWorkerIds(payload))
                    .forEach((workerId, observation) -> encoded.put(
                            workerId,
                            encodeProperties(observation)
                    ));
            return Jsons.toJson(Map.of(
                    "propertiesByWorkerId",
                    encoded
            ));
        });
        return new AdapterEventDispatcher(adapterId, handlers);
    }

    AdapterEventDispatcher(
            String adapterId,
            Map<String, AdapterEventHandler> handlers
    ) {
        if (adapterId == null || adapterId.isBlank()) {
            throw new IllegalArgumentException("adapterId must be non-blank");
        }
        Objects.requireNonNull(handlers, "handlers");
        Map<String, AdapterEventHandler> copied = new LinkedHashMap<>();
        handlers.forEach((eventCode, handler) -> {
            if (eventCode == null
                    || !PLATFORM_ADAPTER_EVENT_PATTERN
                            .matcher(eventCode)
                            .matches()) {
                throw new IllegalArgumentException(
                        "Adapter eventCode must be a "
                                + "platform.adapter event"
                );
            }
            if (EVENTS_SNAPSHOT_EVENT.equals(eventCode)) {
                throw new IllegalArgumentException(
                        EVENTS_SNAPSHOT_EVENT + " is reserved"
                );
            }
            copied.put(
                    eventCode,
                    Objects.requireNonNull(handler, "handler")
            );
        });
        List<String> eventNames = new ArrayList<>(copied.keySet());
        eventNames.add(EVENTS_SNAPSHOT_EVENT);
        Collections.sort(eventNames);
        String eventsSnapshot = Jsons.toJson(Map.of(
                "eventNames",
                List.copyOf(eventNames)
        ));
        copied.put(EVENTS_SNAPSHOT_EVENT, payload -> {
            requireNullPayload(payload);
            return eventsSnapshot;
        });
        this.adapterId = adapterId;
        this.handlers = Collections.unmodifiableMap(copied);
    }

    DeliveryReport dispatch(DeliveryCommand command) {
        Objects.requireNonNull(command, "command");
        boolean serverEvent = command.src() == SERVER;
        boolean kernelSnapshot = command.src() == KERNEL
                && AdapterServiceability.CONNECTION_SNAPSHOT_EVENT.equals(command.messageType());
        if (command.dst() != ADAPTER
                || (!serverEvent && !kernelSnapshot)) {
            return result(
                    command,
                    WorkerDeliveryAdapterErrorCode.ADAPTER_COMMAND_INVALID,
                    "null"
            );
        }
        AdapterEventHandler handler = handlers.get(command.messageType());
        if (handler == null) {
            return result(
                    command,
                    WorkerDeliveryAdapterErrorCode.ADAPTER_EVENT_UNSUPPORTED,
                    "null"
            );
        }

        String payload;
        try {
            payload = handler.execute(command.payload());
            if (payload == null || payload.isBlank()) {
                throw new IllegalStateException(
                        "Adapter event result must be present"
                );
            }
        } catch (InvalidPayload error) {
            return result(
                    command,
                    WorkerDeliveryAdapterErrorCode.ADAPTER_COMMAND_INVALID,
                    "null"
            );
        } catch (Exception error) {
            LOGGER.log(
                    System.Logger.Level.WARNING,
                    "errorCode={0} operation={1} adapterId={2} "
                            + "messageType={3} failureType={4}",
                    WorkerDeliveryAdapterErrorCode
                            .ADAPTER_EVENT_EXECUTION_FAILED.code(),
                    "adapterEvent.dispatch",
                    adapterId,
                    command.messageType(),
                    error.getClass().getName()
            );
            return result(
                    command,
                    WorkerDeliveryAdapterErrorCode
                            .ADAPTER_EVENT_EXECUTION_FAILED,
                    "null"
            );
        }
        return DeliveryReport.fromCommand(
                command,
                ADAPTER,
                adapterId,
                ADAPTER_COMMAND_SUCCEEDED,
                "",
                payload
        );
    }

    private DeliveryReport result(
            DeliveryCommand command,
            WorkerDeliveryAdapterErrorCode errorCode,
            String payload
    ) {
        return DeliveryReport.fromCommand(
                command,
                ADAPTER,
                adapterId,
                ADAPTER_COMMAND_FAILED,
                Integer.toString(errorCode.code()),
                payload
        );
    }

    private static void requireNullPayload(String payload) {
        if (!"null".equals(payload)) {
            throw new InvalidPayload(
                    "Adapter event payload must be null"
            );
        }
    }

    private static Map<String, Object> encodeProperties(
            WorkerPropertiesObservation observation
    ) {
        Map<String, Object> encoded = new LinkedHashMap<>();
        encoded.put("updatedAtMillis", observation.updatedAtMillis());
        encoded.put("properties", observation.properties());
        return encoded;
    }

    @FunctionalInterface
    interface AdapterEventHandler {
        String execute(String payload) throws Exception;
    }
}
