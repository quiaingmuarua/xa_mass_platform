package com.xa.mass.server.project;

import com.xa.mass.server.project.ProjectDefinition.PoolBinding;
import com.xa.mass.server.project.ProjectDefinition.TargetedBinding;
import com.xa.mass.workermatching.WorkerMatchingCatalog;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.MapPropertySource;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ProjectDirectoryTest {
    @Test void defaultProjectIdIsRetiredAndEveryProjectRequiresDeclaredBindings() {
        var directory = new ProjectDirectory(new ProjectAssemblyProperties(List.of(
                ProjectDefinition.targeted("business", List.of("bound"), null))), List.of());
        directory.requireWorkerGroup("business", "bound");
        directory.requireTargetedAccess("business", "bound");
        directory.requireTargetedFunction("business", "bound", "workerId");
        assertThatThrownBy(() -> directory.requireWorkerGroup("business", "registered-after-startup"))
                .isInstanceOf(com.xa.mass.server.error.ServerException.class);
        assertThatThrownBy(() -> directory.requirePool("business", "bound", "any"))
                .isInstanceOf(com.xa.mass.server.error.ServerException.class);
        assertThatThrownBy(() -> ProjectDefinition.targeted("default", List.of("bound"), null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("retired");
        assertThatThrownBy(() -> new ProjectDefinition("default", List.of(), List.of(), null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("retired");
    }

    @Test void poolFirstBindingsResolveAllPoolGroupsAndValidateAgainstMatchingCatalog() {
        var matching = mock(WorkerMatchingCatalog.class);
        when(matching.groupsForPool("any")).thenReturn(Set.of("g1", "g2"));
        when(matching.groupsForPool("empty-pool")).thenReturn(Set.of());
        when(matching.capabilities("g1")).thenReturn(new WorkerMatchingCatalog.Capabilities(
                Set.of("any", "staging-batch-target"),
                List.of(
                        new WorkerMatchingCatalog.FunctionCapability("workerId", null),
                        new WorkerMatchingCatalog.FunctionCapability("worker.phone", null),
                        new WorkerMatchingCatalog.FunctionCapability("worker.any", "any"),
                        new WorkerMatchingCatalog.FunctionCapability("worker.staging.batch-target", "staging-batch-target"))));
        when(matching.capabilities("g2")).thenReturn(new WorkerMatchingCatalog.Capabilities(
                Set.of("any"),
                List.of(
                        new WorkerMatchingCatalog.FunctionCapability("workerId", null),
                        new WorkerMatchingCatalog.FunctionCapability("worker.any", "any"))));

        var explorer = new ProjectDefinition(
                "explorer",
                List.of(PoolBinding.allGroups("any")),
                List.of(TargetedBinding.of(List.of("g1"), List.of("workerId"))),
                null);
        var restricted = ProjectDefinition.pooled(
                "restricted",
                List.of(PoolBinding.forGroups("staging-batch-target", List.of("g1"))),
                "batch-checks");

        var directory = new ProjectDirectory(new ProjectAssemblyProperties(List.of(explorer)), List.of(restricted), matching);
        var explorerView = directory.require("explorer");
        assertThat(explorerView.workerGroupIds()).containsExactlyInAnyOrder("g1", "g2");
        assertThat(explorerView.poolBindings()).singleElement().satisfies(binding -> {
            assertThat(binding.poolName()).isEqualTo("any");
            assertThat(binding.allPoolGroups()).isTrue();
            assertThat(binding.workerGroupIds()).containsExactlyInAnyOrder("g1", "g2");
        });
        assertThat(explorerView.allowsPool("g1", "any")).isTrue();
        assertThat(explorerView.allowsPool("g2", "any")).isTrue();
        assertThat(explorerView.allowsPool("g1", "staging-batch-target")).isFalse();
        assertThat(explorerView.allowsTargetedFunction("g1", "workerId")).isTrue();
        assertThat(explorerView.allowsTargetedFunction("g1", "worker.phone")).isFalse();
        assertThat(explorerView.allowsTargetedAccess("g2")).isFalse();

        var restrictedView = directory.require("restricted");
        assertThat(restrictedView.allowsPool("g1", "staging-batch-target")).isTrue();
        assertThat(restrictedView.allowsPool("g1", "any")).isFalse();
        assertThat(restrictedView.allowsTargetedAccess("g1")).isFalse();
        assertThatThrownBy(() -> directory.requireTargetedAccess("restricted", "g1"))
                .isInstanceOf(com.xa.mass.server.error.ServerException.class);
        assertThatThrownBy(() -> directory.requirePool("restricted", "g1", "any"))
                .isInstanceOf(com.xa.mass.server.error.ServerException.class);

        // Fail-fast validations against Matching catalog
        assertThatThrownBy(() -> new ProjectDirectory(
                new ProjectAssemblyProperties(List.of(ProjectDefinition.pooled("bad-all", List.of(PoolBinding.allGroups("empty-pool")), null))),
                List.of(), matching))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("matches no configured WorkerGroup");

        assertThatThrownBy(() -> new ProjectDirectory(
                new ProjectAssemblyProperties(List.of(ProjectDefinition.pooled("bad-group",
                        List.of(PoolBinding.forGroups("staging-batch-target", List.of("g2"))), null))),
                List.of(), matching))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("does not enable that Pool");

        assertThatThrownBy(() -> new ProjectDirectory(
                new ProjectAssemblyProperties(List.of(new ProjectDefinition("bad-targeted-pool-fn",
                        List.of(), List.of(TargetedBinding.of(List.of("g1"), List.of("worker.any"))), null))),
                List.of(), matching))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("cannot bind Pool function");

        assertThatThrownBy(() -> new ProjectDirectory(
                new ProjectAssemblyProperties(List.of(new ProjectDefinition("bad-targeted-unknown-fn",
                        List.of(), List.of(TargetedBinding.of(List.of("g1"), List.of("worker.unknown"))), null))),
                List.of(), matching))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unknown targeted function");
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(ProjectAssemblyProperties.class)
    @Import(ProjectDirectory.class)
    static class Binding { }

    @Test void configurationListOverrideRetainsModuleProjectsAndCrossSourceDuplicatesFailStartup() {
        var runner = new ApplicationContextRunner().withUserConfiguration(Binding.class)
                .withBean(ProjectDefinition.class, () -> ProjectDefinition.pooled(
                        "messages", List.of(PoolBinding.forGroups("messaging", List.of("demo-sim"))), null))
                .withInitializer(context -> context.getEnvironment().getPropertySources().addLast(new MapPropertySource("host", Map.of(
                        "xa.mass.project-assembly.projects[0].project-id", "example",
                        "xa.mass.project-assembly.projects[0].pool-bindings[0].pool-name", "example-pool",
                        "xa.mass.project-assembly.projects[0].pool-bindings[0].worker-group-ids[0]", "demo-sim"))));
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(ProjectDirectory.class).projects()).containsOnlyKeys("example", "messages");
        });
        runner.withPropertyValues(
                "xa.mass.project-assembly.projects[0].project-id=replacement",
                "xa.mass.project-assembly.projects[0].targeted-bindings[0].worker-group-ids[0]=new-group").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(ProjectDirectory.class).projects()).containsOnlyKeys("replacement", "messages");
        });
        runner.withPropertyValues(
                "xa.mass.project-assembly.projects[0].project-id=messages",
                "xa.mass.project-assembly.projects[0].targeted-bindings[0].worker-group-ids[0]=demo-sim").run(context ->
                assertThat(context.getStartupFailure()).hasStackTraceContaining("Duplicate Project ID across startup declarations: messages"));
        runner.withPropertyValues(
                "xa.mass.project-assembly.projects[0].project-id=legacy",
                "xa.mass.project-assembly.projects[0].worker-group-ids[0]=demo-sim").run(context ->
                assertThat(context).hasFailed());
        runner.withPropertyValues(
                "xa.mass.project-assembly.projects[0].project-id=legacy-extra",
                "xa.mass.project-assembly.projects[0].targeted-bindings[0].worker-group-ids[0]=demo-sim",
                "xa.mass.project-assembly.projects[0].worker-group-ids[0]=demo-sim").run(context ->
                assertThat(context.getStartupFailure()).hasStackTraceContaining("Unknown or retired xa.mass.project-assembly property"));
    }

    @Test void moduleAndConfiguredProjectsUseTheSameStableCoordinatesAndRejectAllDuplicates() {
        var messages = ProjectDefinition.pooled("messages", List.of(PoolBinding.forGroups("messaging", List.of("demo-sim"))), null);
        var yaml = new ProjectDirectory(new ProjectAssemblyProperties(List.of(messages)), List.of());
        var module = new ProjectDirectory(new ProjectAssemblyProperties(List.of()), List.of(messages));
        assertThat(module.projects()).isEqualTo(yaml.projects());
        assertThat(module.require("messages").workerGroupIds()).containsExactly("demo-sim");
        var combined = new ProjectDirectory(new ProjectAssemblyProperties(List.of(
                ProjectDefinition.targeted("example", List.of("demo-sim"), null))), List.of(messages));
        assertThat(combined.projects()).containsOnlyKeys("example", "messages");
        assertThatThrownBy(() -> new ProjectDirectory(new ProjectAssemblyProperties(List.of(messages)), List.of(messages)))
                .hasMessageContaining("Duplicate Project ID").hasMessageContaining("messages");
        assertThatThrownBy(() -> new ProjectDirectory(new ProjectAssemblyProperties(List.of()), List.of(messages, messages)))
                .hasMessageContaining("Duplicate Project ID");
        assertThatThrownBy(() -> new ProjectDirectory(new ProjectAssemblyProperties(List.of(messages)),
                List.of(ProjectDefinition.targeted("messages", List.of("other"), null))))
                .hasMessageContaining("Duplicate Project ID");
    }

    @Test void declarationsAreImmutableAndBindingChecksHaveNoRuntimeSideEffects() {
        var properties = new ProjectAssemblyProperties(List.of(
                ProjectDefinition.targeted("a", List.of("b-c", "shared"), null),
                ProjectDefinition.targeted("a-b", List.of("c", "shared"), null)));
        var directory = new ProjectDirectory(properties, List.of());
        var restart = new ProjectDirectory(properties, List.of());
        assertThat(directory.projects()).isEqualTo(restart.projects());
        directory.requireWorkerGroup("a", "shared");
        directory.requireWorkerGroup("a-b", "shared");
        assertThatThrownBy(() -> directory.require("a").workerGroupIds().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> directory.projects().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> directory.require("absent")).isInstanceOf(com.xa.mass.server.error.ServerException.class);
        assertThatThrownBy(() -> directory.requireWorkerGroup("a", "c"))
                .isInstanceOf(com.xa.mass.server.error.ServerException.class);
    }

    @Test void invalidConfigurationFailsWithoutInventingDefaults() {
        assertThat(new ProjectAssemblyProperties(null).projects()).isEmpty();
        assertThatThrownBy(() -> ProjectDefinition.targeted(" ", List.of("g"), null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ProjectDefinition("p", List.of(), List.of(), null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PoolBinding.forGroups("any", List.of("g", "g")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PoolBinding("any", List.of("g"), true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PoolBinding("any", List.of(), false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ProjectDefinition("p",
                List.of(PoolBinding.forGroups("any", List.of("g1")), PoolBinding.forGroups("any", List.of("g2"))),
                List.of(), null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ProjectDefinition("p", List.of(),
                List.of(TargetedBinding.allFunctions(List.of("g1")), TargetedBinding.allFunctions(List.of("g1"))), null))
                .isInstanceOf(IllegalArgumentException.class);
        var project = ProjectDefinition.targeted("p", List.of("g"), null);
        assertThatThrownBy(() -> new ProjectAssemblyProperties(List.of(project, project)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void exclusiveScenarioOwnerCanAtomicallyReplaceItsDeclaredBindings() {
        var directory = new ProjectDirectory(new ProjectAssemblyProperties(List.of(
                ProjectDefinition.targeted("plain", List.of("g1"), null))),
                List.of(ProjectDefinition.pooled("batch-checks",
                        List.of(PoolBinding.forGroups("batch-check-target", List.of("app-a-sim"))), "batch-checks")));

        directory.replaceProjectBindings("batch-checks", "batch-checks",
                List.of(PoolBinding.forGroups("batch-check-target", List.of("app-a-sim", "app-b-sim"))), List.of());
        assertThat(directory.require("batch-checks").workerGroupIds()).containsExactly("app-a-sim", "app-b-sim");
        directory.requirePool("batch-checks", "app-b-sim", "batch-check-target");

        directory.replaceProjectBindings("batch-checks", "batch-checks",
                List.of(PoolBinding.forGroups("batch-check-target", List.of("app-b-sim"))), List.of());
        assertThatThrownBy(() -> directory.requireWorkerGroup("batch-checks", "app-a-sim"))
                .isInstanceOf(com.xa.mass.server.error.ServerException.class);

        // Reject wrong owner, non-exclusive project, or empty bindings
        assertThatThrownBy(() -> directory.replaceProjectBindings("batch-checks", "other-owner",
                List.of(PoolBinding.forGroups("batch-check-target", List.of("app-a-sim"))), List.of()))
                .isInstanceOf(com.xa.mass.server.error.ServerException.class);
        assertThatThrownBy(() -> directory.replaceProjectBindings("plain", "plain",
                List.of(PoolBinding.forGroups("any", List.of("g2"))), List.of()))
                .isInstanceOf(com.xa.mass.server.error.ServerException.class);
        assertThatThrownBy(() -> directory.replaceProjectBindings("batch-checks", "batch-checks", List.of(), List.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
