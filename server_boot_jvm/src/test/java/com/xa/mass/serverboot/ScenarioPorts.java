package com.xa.mass.serverboot;

import java.io.IOException;
import java.net.ServerSocket;

/** Both endpoints must be known before the test starts Spring and reused across restarts. */
record ScenarioPorts(int http, int adapter) {
    static ScenarioPorts allocate() throws IOException {
        // Keep the HTTP socket bound while asking the OS for a distinct WebSocket port.
        try (var http = new ServerSocket(0); var adapter = new ServerSocket(0)) {
            return new ScenarioPorts(http.getLocalPort(), adapter.getLocalPort());
        }
    }
}
