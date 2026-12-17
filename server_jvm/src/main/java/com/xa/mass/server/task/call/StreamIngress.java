package com.xa.mass.server.task.call;

import com.xa.mass.server.task.call.TaskRpcStreamService.PrivateInput;

/** Internal handoff from a verified connection. Never wait for an application consumer. */
interface StreamIngress {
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
        default PrivateInput takePrivateInput() { return null; }
        /** Verify the data-derived receipt before a private Report can enter the persistent result lane. */
        default boolean sealReceipt(long lastSeq, long bytes, String sha256) { return false; }
        void data(long seq, String data);
        void failed(String reason);
    }
}
