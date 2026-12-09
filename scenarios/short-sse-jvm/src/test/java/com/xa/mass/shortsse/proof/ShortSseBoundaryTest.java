package com.xa.mass.shortsse.proof;

import java.io.IOException;
import java.nio.file.Path;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

@Tag("short-sse-boundary")
class ShortSseBoundaryTest {
    @Test void firstEvent() throws Exception { run("firstEvent"); }
    @Test void framingAndIsolation() throws Exception { run("framingAndIsolation"); }
    @Test void authorizationAndBinding() throws Exception { run("authorizationAndBinding"); }
    @Test void slowReadAndCancel() throws Exception { run("slowReadAndCancel"); }
    @Test void disconnectAndIntegrity() throws Exception { run("disconnectAndIntegrity"); }
    @Test void deadlineAndCleanup() throws Exception { run("deadlineAndCleanup"); }

    private static void run(String test) throws IOException, InterruptedException {
        var python = System.getenv().getOrDefault("XA_MASS_PYTHON_EXECUTABLE", "python3");
        var proof = new ProcessBuilder(python, "-u",
                Path.of("src/test/python/acceptance.py").toString(), test)
                .inheritIO().start();
        try {
            assertEquals(0, proof.waitFor(), test + " failed; see build/short-sse/" + test);
        } finally {
            proof.destroy();
        }
    }
}
