package com.xa.mass.server.delivery.adapter;

import com.xa.mass.server.delivery.adapter.builtin.BuiltInWorkerDeliveryAdapter;
import com.xa.mass.server.delivery.adapter.builtin.BuiltInWorkers;
import com.xa.mass.server.delivery.adapter.builtin.BuiltInWorkerHost;
import com.xa.mass.server.delivery.application.WorkerDeliveryService;
import com.xa.mass.server.task.call.TaskRpcStreamService;
import com.xa.mass.server.worker.endpoint.WorkerEndpointDirectory;
import com.xa.mass.kernel.worker.WorkerResourceCatalog;
import com.xa.mass.kernel.worker.WorkerResourceCatalog.WorkerDescriptor;
import com.xa.mass.server.worker.endpoint.WorkerTransportType;
import com.xa.mass.server.worker.connection.WorkerConnectionControlStore;
import com.xa.mass.server.worker.identity.WorkerIdentityService;
import com.xa.mass.server.worker.preparation.WorkerProviderAdmission;
import com.xa.mass.workerdelivery.adapter.application.WorkerDeliveryAdapterManager;
import com.xa.mass.workerdelivery.adapter.application.VerifiedRouteExtension;
import com.xa.mass.workerdelivery.adapter.netty.NettyWorkerDeliveryAdapterConfig;
import com.xa.mass.workerdelivery.adapter.netty.NettyWorkerDeliveryAdapterFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.beans.factory.ObjectProvider;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(
        ServerWorkerDeliveryAdapterProperties.class
)
public class ServerWorkerDeliveryAdapterConfiguration {

    @Bean
    WorkerRouteVerificationBatcher workerRouteVerificationBatcher(
            ServerWorkerDeliveryAdapterProperties properties,
            WorkerResourceCatalog workerCatalog,
            WorkerConnectionControlStore connectionControls, WorkerIdentityService identities, WorkerProviderAdmission providers
    ) {
        return new WorkerRouteVerificationBatcher(
                workerCatalog,
                connectionControls,
                identities, providers,
                properties.verificationQueueCapacity(),
                properties.verificationTimeout()
        );
    }

    @Bean
    WorkerDeliveryAdapterManager workerDeliveryAdapterManager(
            ServerWorkerDeliveryAdapterProperties properties,
            WorkerEndpointDirectory endpointDirectory,
            WorkerRouteVerificationBatcher routeVerifier,
            ObjectProvider<VerifiedRouteExtension> routeExtension,
            ObjectProvider<BuiltInWorkerDeliveryAdapter> builtIn
    ) {
        WorkerDeliveryAdapterManager manager =
                new WorkerDeliveryAdapterManager();
        var extension = routeExtension.getIfAvailable();
        NettyWorkerDeliveryAdapterFactory factory =
                new NettyWorkerDeliveryAdapterFactory(
                        properties.remoteBaseUrl(),
                        properties.remoteRequestTimeout(),
                        routeVerifier, extension
                );
        properties.instances().forEach((adapterId, config) -> {
            requireMatchingEndpoint(adapterId, config, endpointDirectory);
            manager.register(factory.create(adapterId, config));
        });
        builtIn.ifAvailable(manager::register);
        return manager;
    }

    // The manager still owns start/close. Management reads the very same installation.
    @Bean(destroyMethod = "")
    BuiltInWorkerDeliveryAdapter builtInDelivery(
            ObjectProvider<VerifiedRouteExtension> routeExtension,
            ObjectProvider<BuiltInWorkers> workers,
            ObjectProvider<BuiltInWorkerHost> hosts,
            ObjectProvider<TaskRpcStreamService.Definition> streaming,
            WorkerIdentityService identities, WorkerResourceCatalog catalog,
            ObjectProvider<WorkerDeliveryService> delivery
    ) {
        var local = workers.orderedStream().toList();
        var host = hosts.getIfAvailable();
        if (local.isEmpty() && host == null) return null;
        return new BuiltInWorkerDeliveryAdapter(local, identities, catalog, delivery.getObject(),
                streaming.getIfAvailable(), routeExtension.getIfAvailable(), host);
    }

    private static void requireMatchingEndpoint(
            String adapterId,
            NettyWorkerDeliveryAdapterConfig config,
            WorkerEndpointDirectory endpointDirectory
    ) {
        WorkerTransportType transportType = switch (config.type()) {
            case WEBSOCKET -> WorkerTransportType.WEBSOCKET;
            case SOCKET -> WorkerTransportType.SOCKET;
        };
        if (!endpointDirectory.contains(adapterId, transportType)) {
            throw new IllegalArgumentException(
                    "Adapter "
                            + adapterId
                            + ": a matching worker-endpoints endpoint must "
                            + "be configured"
            );
        }
    }
}
