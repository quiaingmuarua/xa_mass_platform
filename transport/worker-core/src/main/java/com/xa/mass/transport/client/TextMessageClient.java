package com.xa.mass.transport.client;

/**
 * Reconnecting, full-duplex text message connection used by one Worker.
 *
 * <p>The implementation owns network framing and reconnect mechanics. One
 * physical connection preserves its protocol read order. Callbacks not yet
 * admitted from superseded physical connections are suppressed, while a
 * callback already admitted may finish after an attempt is replaced or the
 * Client is closed. {@link #close()} commits terminal state and requests
 * current connection teardown; callers receive no callback-completion fence
 * from that operation.
 * Transient disconnect and failure handling stays inside the Client. Once the
 * current endpoint will no longer reconnect, the Client emits one
 * {@code onEndpointTerminated} callback for the terminal transition.
 * {@link #send(String)} is thread-safe and only reports whether the current
 * network stack accepted the message. Implementations do not cache Worker
 * business messages.
 */
public interface TextMessageClient extends AutoCloseable {

    enum CloseReason {
        NORMAL,
        PROTOCOL_ERROR,
        SEND_FAILURE
    }

    void start(Listener listener);

    /** True only for Clients that report individual physical attempts. */
    default boolean observesConnections() { return false; }

    boolean send(String message);

    /**
     * Closes only the current connection. A running client reconnects using
     * its existing endpoint and reconnect policy.
     */
    void closeCurrent(CloseReason reason);

    @Override
    void close();

    /** A send capability for just the physical connection which admitted a Command. */
    interface Connection {
        boolean current();

        /** Reject if stale or the encoded frame would exceed the connection's queue budget. */
        boolean send(String message, int maxQueuedBytes);
    }

    interface Listener {

        void onOpen();

        default void onOpen(Connection connection) { onOpen(); }

        void onMessage(String message);

        default void onMessage(Connection connection, String message) {
            onMessage(message);
        }

        /** Even a transient disconnect revokes connection-bound work. */
        default void onDisconnected(Connection connection) {}

        /**
         * The current endpoint will not reconnect again. This terminates the
         * current Worker run; a host may explicitly start the Worker again.
         */
        void onEndpointTerminated();
    }
}
