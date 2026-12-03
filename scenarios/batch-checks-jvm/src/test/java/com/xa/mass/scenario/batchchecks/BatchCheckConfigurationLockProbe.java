package com.xa.mass.scenario.batchchecks;

import java.nio.file.Path;

/** Separate JVM witness for the configuration file's process lock. */
public final class BatchCheckConfigurationLockProbe {
    public static void main(String[] args) {
        try (var store = new BatchCheckConfigurationStore(Path.of(args[0]), BatchCheckTestSettings::seed, BatchCheckTestSettings.contracts())) {
            store.view();
            System.out.println("ACQUIRED");
        } catch (BatchCheckConfigurationException unavailable) {
            if (!(unavailable.getCause() instanceof java.io.IOException)
                    || !unavailable.getCause().getMessage().contains("already owned")) throw unavailable;
            System.out.println("BUSY");
            System.exit(2);
        }
    }
}
