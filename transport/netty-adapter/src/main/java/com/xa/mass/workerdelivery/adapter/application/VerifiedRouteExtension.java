package com.xa.mass.workerdelivery.adapter.application;

import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryCommand;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryReport;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.*;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.WORKER_COMMAND_FAILED;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.WORKER_COMMAND_SUCCEEDED;

/** Optional consumer on a verified physical connection or installed local binding. Callbacks must not block on remote I/O. */
public interface VerifiedRouteExtension {
    enum Dispatch { PASS, SENT, REJECTED }

    /** Project a complete observation for the current route. Patches can inherit an older cached baseline. */
    default java.util.Map<String, String> observe(Route route, boolean local, String providerUser,
            boolean replaced, java.util.Map<String, String> properties) {
        return properties;
    }

    Dispatch deliver(Route route, DeliveryCommand command);

    /** True when the report was consumed locally. False continues normal report admission. */
    boolean receive(Route route, DeliveryReport report);

    void disconnected(Route route);

    /**
     * One verified route generation. Only extension-delivered TASKs use this slot.
     * Retain the original opaque correlation, never the wire input or a consumer.
     */
    abstract class Route {
        private String forward;
        private long deadline;

        public abstract String workerId();
        /** From the same Server verification of this route. */
        public abstract String verifiedGroupId();
        public abstract boolean current();

        /** Local configuration replacements can exclude earlier Server sessions before input transfer. */
        public long admissionStartNanos() { return 0L; }
        protected abstract boolean write(DeliveryCommand command);
        public abstract void close();

        private boolean live() {
            if (forward != null && (System.currentTimeMillis() >= deadline || !current())) forward = null;
            return forward != null;
        }

        /** A late control cannot affect the next delivery or close an already completed route. */
        public final synchronized boolean send(DeliveryCommand command) {
            if (command.dst() != WORKER || command.forward().isEmpty()) return false;
            if (command.src() == ADAPTER) {
                return !live() || !forward.equals(command.forward()) || write(command);
            }
            if (command.src() != TASK || live() || !current()
                    || System.currentTimeMillis() >= command.executeBeforeMillis()) return false;
            forward = command.forward();
            deadline = command.executeBeforeMillis();
            if (write(command)) return true;
            forward = null;
            return false;
        }

        /** Call only after the extension has checked the payload contract. Consume at most once. */
        public final synchronized boolean acceptTerminal(DeliveryReport report) {
            if (!live() || report.src() != WORKER || report.dst() != TASK
                    || !workerId().equals(report.sourceId()) || !forward.equals(report.forward())
                    || !(WORKER_COMMAND_FAILED.equals(report.messageType())
                    || WORKER_COMMAND_SUCCEEDED.equals(report.messageType()))) return false;
            forward = null;
            return true;
        }
    }
}
