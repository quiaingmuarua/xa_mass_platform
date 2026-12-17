package com.xa.mass.server.task.call;

import com.xa.mass.server.delivery.adapter.ServerWorkerDeliveryAdapterProperties;
import com.xa.mass.server.task.call.TaskRpcStreamService.Definition;
import com.xa.mass.workerdelivery.adapter.netty.NettyWorkerDeliveryAdapterConfig;
import org.springframework.context.annotation.Bean;

/** Explicitly import alongside one Definition. Plain Server assemblies install neither a route nor a timer. */
public final class TaskRpcStreamConfiguration {
    @Bean StreamSessions streamSessions(Definition definition, ServerWorkerDeliveryAdapterProperties adapters) {
        if (adapters.instances().values().stream().noneMatch(adapter ->
                adapter.type() == NettyWorkerDeliveryAdapterConfig.Type.WEBSOCKET))
            throw new IllegalArgumentException("Streaming requires a local WebSocket adapter");
        return new StreamSessions(definition);
    }

    @Bean StreamRoutes rpcStreamRoutes(StreamIngress ingress, Definition definition) {
        return new StreamRoutes(ingress, definition);
    }

    @Bean TaskRpcStreamService taskRpcStreamService(StreamSessions sessions, TaskRpcCallService calls) {
        return new TaskRpcStreamService(sessions, calls);
    }
}
