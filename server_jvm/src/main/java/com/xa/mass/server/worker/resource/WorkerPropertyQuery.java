package com.xa.mass.server.worker.resource;

import com.xa.mass.kernel.worker.WorkerResourceCatalog;
import com.xa.mass.server.delivery.adapter.ServerWorkerDeliveryAdapterProperties;
import com.xa.mass.server.delivery.adapter.builtin.BuiltInWorkerDeliveryAdapter;
import com.xa.mass.server.delivery.directcall.DirectCallService;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.worker.endpoint.WorkerEndpointDirectory;
import com.xa.mass.server.worker.endpoint.WorkerTransportType;
import com.xa.mass.server.worker.identity.WorkerIdentityService;
import com.xa.mass.server.worker.preparation.WorkerProviderAdmission;
import com.xa.mass.workerdelivery.adapter.application.AdapterServiceability;
import com.xa.mass.workerdelivery.json.Jsons;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol;
import com.xa.mass.workermatching.WorkerProperties;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

/** Management-only observation. Never takes targets from a caller-provided list or Preview sample. */
@Service
public final class WorkerPropertyQuery {
    private final WorkerResourceCatalog catalog;
    private final WorkerProperties facts;
    private final WorkerIdentityService identities;
    private final WorkerProviderAdmission providers;
    private final ObjectProvider<BuiltInWorkerDeliveryAdapter> local;
    private final DirectCallService calls;
    private final List<String> remote;

    public WorkerPropertyQuery(WorkerResourceCatalog catalog, WorkerProperties facts,
            WorkerIdentityService identities, WorkerProviderAdmission providers,
            ObjectProvider<BuiltInWorkerDeliveryAdapter> local, DirectCallService calls,
            ServerWorkerDeliveryAdapterProperties adapters, WorkerEndpointDirectory endpoints) {
        this.catalog = catalog;
        this.facts = facts;
        this.identities = identities;
        this.providers = providers;
        this.local = local;
        this.calls = calls;
        remote = adapters.instances().keySet().stream()
                .filter(id -> endpoints.contains(id, WorkerTransportType.WEBSOCKET)).toList();
    }

    public record Selection(Map<String, Long> deadlines, boolean complete, String providerUserId) {}

    public Selection observe(String group, String localName, Map<String, String> match,
                             String ordinalProperty, String deadlineProperty) {
        try {
            var endpoints = new TreeMap<String, String>();
            boolean complete = true;
            if (localName != null) {
                var adapter = local.getIfAvailable();
                if (adapter != null) for (String id : adapter.installedIds(group, localName))
                    endpoints.put(id, WorkerEndpointDirectory.BUILT_IN);
            } else {
                complete = connected(group, match, endpoints);
            }

            var deadlines = new LinkedHashMap<String, Long>();
            var ordinals = new HashSet<String>();
            var owners = new HashSet<String>();
            var ids = List.copyOf(endpoints.keySet());
            for (int i = 0; i < ids.size(); i += WorkerProperties.MAX_BATCH_SIZE) {
                var batch = ids.subList(i, Math.min(i + WorkerProperties.MAX_BATCH_SIZE, ids.size()));
                var bindings = catalog.getWorkerDescriptors(batch);
                var snapshots = facts.loadWorkerFacts(group, batch);
                var users = identities.providerOwners(group, batch).get(5, TimeUnit.SECONDS);
                for (String id : batch) {
                    var binding = bindings.get(id);
                    var snapshot = snapshots.get(id);
                    if (binding == null || !group.equals(binding.workerGroupId())
                            || !endpoints.get(id).equals(binding.endpointManagerId())
                            || (localName == null && providers.accepts(group)) != users.containsKey(id)
                            || snapshot == null || !snapshot.workerProperties().entrySet().containsAll(match.entrySet())
                            || !(snapshot.workerProperties().get(ordinalProperty) instanceof String ordinal)
                            || !ordinal.matches("[1-9][0-9]{0,8}") || !ordinals.add(ordinal)
                            || !(snapshot.platformProperties().getOrDefault(deadlineProperty, 0L) instanceof Number time)
                            || time.longValue() < 0 || time.doubleValue() != time.longValue()) {
                        complete = false;
                        continue;
                    }
                    owners.add(users.getOrDefault(id, ""));
                    deadlines.put(id, time.longValue());
                }
            }
            return new Selection(Collections.unmodifiableMap(deadlines), complete && owners.size() <= 1,
                    owners.size() == 1 && !owners.contains("") ? owners.iterator().next() : null);
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new ServerException(ServerErrorCode.WORKER_RESOURCE_UNAVAILABLE, "workerResource.observeSelection",
                    null, failure);
        }
    }

    private boolean connected(String group, Map<String,String> match, Map<String,String> endpoints) throws Exception {
        boolean complete = true;
        String payload = Jsons.toJson(Map.of("workerGroupId", group, "properties", match));
        for (String adapter : remote) {
            var result = query(adapter, payload);
            if (!(result.get("workerIds") instanceof List<?> ids)
                    || !(result.get("unknown") instanceof Long unknown) || unknown < 0)
                throw new IllegalStateException("Malformed observation");
            if (unknown > 0) complete = false;
            for (var id : ids) {
                if (!(id instanceof String worker) || worker.isBlank()
                        || endpoints.putIfAbsent(worker, adapter) != null || endpoints.size() > 15_000)
                    throw new IllegalStateException("Invalid or ambiguous route");
            }
        }
        return complete;
    }

    /** Upgrade preflight only. Bound discovery by current Adapter connections, never by stale registrations. */
    public Set<String> missingProperties(String group, Map<String,String> match, Map<String,String> qualified,
                                         Set<String> anyOf, String report) {
        try {
            var endpoints = new TreeMap<String,String>();
            if (!connected(group, match, endpoints)) throw new IllegalStateException("Incomplete property observation");
            var ids = List.copyOf(endpoints.keySet());
            var result = new TreeSet<String>();
            for (int i = 0; i < ids.size(); i += WorkerProperties.MAX_BATCH_SIZE) {
                var batch = ids.subList(i, Math.min(i + WorkerProperties.MAX_BATCH_SIZE, ids.size()));
                var snapshots = facts.loadWorkerFacts(group, batch);
                for (var id : batch) {
                    var snapshot = snapshots.get(id);
                    if (snapshot == null || !snapshot.workerProperties().entrySet().containsAll(match.entrySet()))
                        throw new IllegalStateException("Changed property observation");
                    // The Adapter matches raw wire facts. Only the Server publication
                    // includes verified qualification, never trust a self-declared value.
                    if (!snapshot.workerProperties().entrySet().containsAll(qualified.entrySet())) continue;
                    if (!(snapshot.workerProperties().get(report) instanceof String name))
                        throw new IllegalStateException("Missing report identity");
                    if (Collections.disjoint(anyOf, snapshot.workerProperties().keySet())) result.add(name);
                }
            }
            return Collections.unmodifiableSet(result);
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new ServerException(ServerErrorCode.WORKER_RESOURCE_UNAVAILABLE, "workerResource.missingProperties",
                    null, failure);
        }
    }

    private Map<String, Object> query(String adapter, String payload) throws Exception {
        var call = calls.beginAdapterCall(adapter, AdapterServiceability.PROPERTIES_QUERY_EVENT, payload, null);
        try {
            var outcome = call.completion().toCompletableFuture().get(call.timeoutMillis(), TimeUnit.MILLISECONDS);
            if (!outcome.observed() || !WorkerDeliveryProtocol.ADAPTER_COMMAND_SUCCEEDED.equals(outcome.messageType()))
                throw new IllegalStateException("Adapter observation unavailable");
            return Jsons.parseObject(outcome.opaqueResultPayload());
        } finally {
            calls.cancel(call);
        }
    }
}
