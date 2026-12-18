package com.xa.mass.server.delivery.adapter.builtin;

/** An application that can install local stream declarations after the Adapter starts. */
public interface BuiltInWorkerHost {
    boolean supports(String group, String event);
    /** Includes stopped declarations whose historical Worker IDs can still receive late commands. */
    default java.util.Set<String> priorDeclarations() { return java.util.Set.of(); }
    void started(Routes routes);

    interface Routes {
        /** Always takes ownership of release, including rejected installs. Runs after the last local send exits. */
        void install(BuiltInWorkers workers, Runnable release);

        /** False means busy and unchanged. Otherwise stop intake and retire after the last execution. */
        boolean withdraw(String name, boolean onlyIfIdle);

        Observation observe(String name);
    }

    record Observation(int accepting, int active, boolean draining) {
        public static final Observation ABSENT = new Observation(0, 0, false);
    }
}
