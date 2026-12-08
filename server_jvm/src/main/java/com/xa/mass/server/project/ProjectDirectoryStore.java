package com.xa.mass.server.project;

import java.io.IOException;
import java.util.List;
import java.util.function.UnaryOperator;

/**
 * Package-local persistence boundary for host/control-plane {@link ProjectDirectory} entries.
 *
 * <p>Module-contributed Spring Bean {@link ProjectDefinition}s remain in-memory only and are never
 * stored here. Hot-path reads hit only {@link ProjectDirectory}'s immutable in-memory snapshot.
 */
interface ProjectDirectoryStore {
    boolean isWritable();

    List<ProjectDefinition> load(
            List<ProjectDefinition> bootstrapSeed,
            UnaryOperator<List<ProjectDefinition>> validator) throws IOException;

    void createProject(ProjectDefinition definition) throws IOException;

    void updateProject(ProjectDefinition definition) throws IOException;

    void deleteProject(String projectId) throws IOException;

    static ProjectDirectoryStore readOnly() {
        return new ReadOnlyConfigStore();
    }

    final class ReadOnlyConfigStore implements ProjectDirectoryStore {
        @Override
        public boolean isWritable() {
            return false;
        }

        @Override
        public List<ProjectDefinition> load(
                List<ProjectDefinition> bootstrapSeed,
                UnaryOperator<List<ProjectDefinition>> validator) {
            return validator.apply(bootstrapSeed);
        }

        @Override
        public void createProject(ProjectDefinition definition) {
            throw new UnsupportedOperationException("Project directory is read-only");
        }

        @Override
        public void updateProject(ProjectDefinition definition) {
            throw new UnsupportedOperationException("Project directory is read-only");
        }

        @Override
        public void deleteProject(String projectId) {
            throw new UnsupportedOperationException("Project directory is read-only");
        }
    }
}
