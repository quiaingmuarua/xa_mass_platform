package com.xa.mass.workerdelivery.adapter.application;

import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryCommand;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryReport;

/** Optional local consumer on a verified WebSocket route. Callbacks must not block on remote I/O. */
public interface VerifiedRouteExtension {
    enum Dispatch { PASS, SENT, REJECTED }

    Dispatch deliver(Route route, DeliveryCommand command);

    /** True when the report was consumed locally. False continues normal report admission. */
    boolean receive(Route route, DeliveryReport report);

    void disconnected(Route route);

    /** Stable for one physical connection, including when its Worker establishes a replacement. */
    interface Route {
        String workerId();
        /** From the same Server verification of this physical connection. */
        String verifiedGroupId();
        boolean current();
        boolean send(DeliveryCommand command);
        void close();
    }
}
