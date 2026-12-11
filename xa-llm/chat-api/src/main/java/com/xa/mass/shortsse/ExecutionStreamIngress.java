package com.xa.mass.shortsse;

/**
 * Optional, process-local receiver for the short-stream Scenario. Callbacks must never
 * wait for the HTTP consumer. The ordinary Adapter assembly has no receiver.
 */
public interface ExecutionStreamIngress {
    /** Returns null unless this is the first binding for a live Server-issued stream. */
    Binding bind(String streamId, String workerId, String forward, long executeBeforeMillis, Control control);

    interface Control extends Runnable {
        /** Cancel on the exact connection that received the Command, then forget the binding. */
        @Override void run();

        /** Forget the binding after the receiver has verified the stream's final Result. */
        void detach();
    }

    interface Binding {
        /** One transfer from per-call memory to the verified physical connection. */
        default java.util.Map<String, Object> takePrivateInput() { return null; }
        /** Verify the data-derived receipt before a Chat Report can enter the persistent result lane. */
        default boolean sealReceipt(long lastSeq, long bytes, String sha256) { return false; }
        /** Observe an allowlisted milestone from the bound Chat connection. */
        default void workerTrace(String stage, String provider, Integer status, String cause) {}
        void data(long seq, String data);
        void failed(String reason);
    }
}
