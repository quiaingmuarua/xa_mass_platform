package com.xa.mass.server.user;

import com.xa.mass.server.assembly.controlplane.PgFixture;
import com.xa.mass.server.project.ProjectDirectory;
import java.io.IOException;
import java.nio.file.Path;
import tools.jackson.databind.json.JsonMapper;

public final class TestDirectory {
    private TestDirectory() {}

    public static UserDirectory open(Path seed, ProjectDirectory projects) throws IOException {
        var database = PgFixture.open(seed,seed);
        var store = new PostgresUserDirectoryStore(database,JsonMapper.builder().build()) {
            @Override public void close() throws IOException {
                try { database.close(); }
                catch (java.sql.SQLException failure) { throw new IOException(failure); }
            }
        };
        return new UserDirectory(projects,store,java.util.Map.of(),null,
                new com.xa.mass.server.worker.preparation.WorkerProviderAdmission("supply"));
    }
}
