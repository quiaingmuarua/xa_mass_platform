package com.xa.mass.server;

import com.xa.mass.serverboot.ServerBootConfiguration;
import org.springframework.boot.SpringApplication;

/** The sole executable Server entry; preview adds three business scenarios. */
public final class XaMassServerApplication {
    private XaMassServerApplication() {}

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0].equals("db")) {
            com.xa.mass.server.assembly.controlplane.DatabaseCommand.run(args, connection -> {
                if (args.length == 4) com.xa.mass.scenario.batchchecks.BatchCheckScenarioConfiguration.initialize(
                        connection, java.nio.file.Files.readString(java.nio.file.Path.of(args[3])));
            });
            return;
        }
        SpringApplication.run(ServerBootConfiguration.class, args);
    }
}
