package com.xa.mass.worker.execution;

import java.io.IOException;
import java.util.Map;

/** Valid only during this Handler call. The SDK owns ordering, correlation and the final receipt. */
public interface WorkerStreamExecution {
    String streamId();

    /** Original scheduling deadline in epoch milliseconds, including the result reserve. */
    long deadlineMillis();

    /** Emit one text fragment. Rejection is terminal even if the producer catches the exception. */
    void emit(String data) throws IOException;

    /** Best-effort application diagnostics. True means accepted locally, never execution success. */
    boolean tryTrace(Map<String, ?> fields);

    /** Register one abort action before starting upstream I/O. Late registration observes cancellation. */
    void onCancel(Runnable action);

    boolean isCancelled();
}
