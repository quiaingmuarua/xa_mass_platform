package com.xa.mass.server.worker.resource;

import com.xa.mass.kernel.worker.WorkerResourceCatalog;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.worker.identity.WorkerIdentityService;
import com.xa.mass.server.worker.scheduling.WorkerSchedulingService;
import com.xa.mass.workermatching.WorkerProperties;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Service;

/** Bounded discovery of provider-owned Worker identities. Registration is not a liveness claim. */
@Service
public final class ServiceWorkers {
    private final WorkerResourceCatalog catalog;
    private final WorkerProperties properties;
    private final WorkerIdentityService identities;
    private final WorkerSchedulingService scheduling;

    public ServiceWorkers(WorkerResourceCatalog catalog, WorkerProperties properties,
                          WorkerIdentityService identities, WorkerSchedulingService scheduling) {
        this.scheduling = scheduling;
        this.catalog = catalog;
        this.properties = properties;
        this.identities = identities;
    }

    public record Entry(String workerId, String user, Map<String, Object> facts, String scheduling) {}
    public record Sample(int sampled, List<Entry> entries) {}

    /** The provider never receives other owners, properties, Group counts or scheduling totals. */
    public Map<String, String> ownScheduling(String group, String user) {
        try {
            return readOwned(group, user);
        } catch (ServerException known) {
            throw known;
        } catch (RuntimeException failure) {
            throw new ServerException(ServerErrorCode.WORKER_RESOURCE_UNAVAILABLE,
                    "serviceWorkers.ownScheduling", null, failure);
        }
    }

    private Map<String, String> readOwned(String group, String user) {
        var ids = catalog.sampleWorkerDescriptors(group, 100).entrySet().stream()
                .filter(e -> e.getValue() != null && group.equals(e.getValue().workerGroupId()))
                .map(Map.Entry::getKey).toList();
        if (ids.isEmpty()) return Map.of();
        var owners = identities.providerOwners(group, ids).orTimeout(5, TimeUnit.SECONDS).join();
        var owned = ids.stream().filter(id -> user.equals(owners.get(id))).toList();
        if (owned.isEmpty()) return Map.of();
        var result = new TreeMap<String, String>();
        scheduling.observe(group, owned).statesByWorkerId().forEach((id, state) -> result.put(id, state.name()));
        return result;
    }

    public Sample observe(String group, String workerId) {
        var bindings = workerId == null ? catalog.sampleWorkerDescriptors(group, 1000)
                : catalog.getWorkerDescriptors(List.of(workerId));
        var ids = bindings.entrySet().stream()
                .filter(e -> e.getValue() != null && group.equals(e.getValue().workerGroupId()))
                .map(Map.Entry::getKey).toList();
        var entries = new ArrayList<Entry>();
        for (int i = 0; i < ids.size(); i += WorkerProperties.MAX_BATCH_SIZE) {
            var page = ids.subList(i, Math.min(ids.size(), i + WorkerProperties.MAX_BATCH_SIZE));
            var owners = identities.providerOwners(group, page).orTimeout(5, TimeUnit.SECONDS).join();
            var facts = properties.loadWorkerFacts(group, page);
            var states = scheduling.observe(group, page).statesByWorkerId();
            for (String id : page) {
                String user = owners.get(id);
                if (user != null && facts.get(id) != null)
                    entries.add(new Entry(id, user, facts.get(id).workerProperties(), states.get(id).name()));
            }
        }
        return new Sample(bindings.size(), List.copyOf(entries));
    }

    public boolean matchesClient(String group, Entry entry, String clientKey) {
        return identities.matchesProviderClient(group, entry.user(), clientKey, entry.workerId());
    }
}
