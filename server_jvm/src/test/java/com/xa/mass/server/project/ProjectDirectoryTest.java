package com.xa.mass.server.project;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.MapPropertySource;
import static org.assertj.core.api.Assertions.*;

class ProjectDirectoryTest {
    @Test void defaultDeclaresRegisteredScopeWithoutDiscoveringOrProvisioningResources() {
        var directory = new ProjectDirectory(new ProjectAssemblyProperties(List.of(
                new ProjectDefinition("default", List.of(), null), new ProjectDefinition("business", List.of("bound"), null))), List.of());
        assertThat(directory.require("default").workerGroupSource()).isEqualTo("registered");
        assertThat(directory.require("default").workerGroupIds()).isEmpty();
        directory.requireWorkerGroup("default", "registered-after-startup");
        assertThat(directory.require("business").workerGroupSource()).isEqualTo("declared");
        assertThatThrownBy(() -> directory.requireWorkerGroup("business", "registered-after-startup")).isInstanceOf(com.xa.mass.server.error.ServerException.class);
        assertThatThrownBy(() -> new ProjectDefinition("default", List.of("bound"), null)).hasMessageContaining("do not declare bindings");
    }
    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(ProjectAssemblyProperties.class)
    @Import(ProjectDirectory.class)
    static class Binding { }

    @Test void configurationListOverrideRetainsModuleProjectsAndCrossSourceDuplicatesFailStartup() {
        var runner = new ApplicationContextRunner().withUserConfiguration(Binding.class)
                .withBean(ProjectDefinition.class, () -> new ProjectDefinition("messages", List.of("demo-sim"), null))
                .withInitializer(context -> context.getEnvironment().getPropertySources().addLast(new MapPropertySource("host", java.util.Map.of(
                        "xa.mass.project-assembly.projects[0].project-id", "sms",
                        "xa.mass.project-assembly.projects[0].worker-group-ids[0]", "demo-sim"))));
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(ProjectDirectory.class).projects()).containsOnlyKeys("sms", "messages");
        });
        runner.withPropertyValues("xa.mass.project-assembly.projects[0].project-id=replacement",
                "xa.mass.project-assembly.projects[0].worker-group-ids[0]=new-group").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(ProjectDirectory.class).projects()).containsOnlyKeys("replacement", "messages");
        });
        runner.withPropertyValues("xa.mass.project-assembly.projects[0].project-id=messages",
                "xa.mass.project-assembly.projects[0].worker-group-ids[0]=demo-sim").run(context ->
                assertThat(context.getStartupFailure()).hasStackTraceContaining("Duplicate Project ID across startup declarations: messages"));
    }

    @Test void moduleAndConfiguredProjectsUseTheSameStableCoordinatesAndRejectAllDuplicates() {
        var messages = new ProjectDefinition("messages", List.of("demo-sim"), null);
        var yaml = new ProjectDirectory(new ProjectAssemblyProperties(List.of(messages)), List.of());
        var module = new ProjectDirectory(new ProjectAssemblyProperties(List.of()), List.of(messages));
        assertThat(module.projects()).isEqualTo(yaml.projects());
        assertThat(module.require("messages").workerGroupIds()).containsExactly("demo-sim");
        var combined = new ProjectDirectory(new ProjectAssemblyProperties(List.of(
                new ProjectDefinition("sms", List.of("demo-sim"), null))), List.of(messages));
        assertThat(combined.projects()).containsOnlyKeys("sms", "messages");
        assertThatThrownBy(() -> new ProjectDirectory(new ProjectAssemblyProperties(List.of(messages)), List.of(messages)))
                .hasMessageContaining("Duplicate Project ID").hasMessageContaining("messages");
        assertThatThrownBy(() -> new ProjectDirectory(new ProjectAssemblyProperties(List.of()), List.of(messages, messages)))
                .hasMessageContaining("Duplicate Project ID");
        assertThatThrownBy(() -> new ProjectDirectory(new ProjectAssemblyProperties(List.of(messages)),
                List.of(new ProjectDefinition("messages", List.of("other"), null))))
                .hasMessageContaining("Duplicate Project ID");
    }

    @Test void declarationsAreImmutableAndBindingChecksHaveNoRuntimeSideEffects() {
        var properties = new ProjectAssemblyProperties(List.of(
                new ProjectDefinition("a", List.of("b-c", "shared"), null),
                new ProjectDefinition("a-b", List.of("c", "shared"), null)));
        var directory = new ProjectDirectory(properties, java.util.List.of());
        var restart = new ProjectDirectory(properties, java.util.List.of());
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
        assertThatThrownBy(() -> new ProjectDefinition(" ", List.of("g"), null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ProjectDefinition("p", List.of(), null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ProjectDefinition("p", List.of("g", "g"), null))
                .isInstanceOf(IllegalArgumentException.class);
        var project = new ProjectDefinition("p", List.of("g"), null);
        assertThatThrownBy(() -> new ProjectAssemblyProperties(List.of(project, project)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void exclusiveScenarioOwnerCanAtomicallyReplaceItsDeclaredWorkerGroups() {
        var directory = new ProjectDirectory(new ProjectAssemblyProperties(List.of(
                new ProjectDefinition("default", List.of(), null),
                new ProjectDefinition("plain", List.of("g1"), null))),
                List.of(new ProjectDefinition("batch-checks", List.of("app-a-sim"), "batch-checks")));

        directory.replaceProjectWorkerGroups("batch-checks", "batch-checks", List.of("app-a-sim", "app-b-sim"));
        assertThat(directory.require("batch-checks").workerGroupIds()).containsExactly("app-a-sim", "app-b-sim");
        directory.requireWorkerGroup("batch-checks", "app-b-sim");

        directory.replaceProjectWorkerGroups("batch-checks", "batch-checks", List.of("app-b-sim"));
        assertThatThrownBy(() -> directory.requireWorkerGroup("batch-checks", "app-a-sim"))
                .isInstanceOf(com.xa.mass.server.error.ServerException.class);

        // Reject wrong owner, non-exclusive project, registered default project, or empty group list
        assertThatThrownBy(() -> directory.replaceProjectWorkerGroups("batch-checks", "other-owner", List.of("app-a-sim")))
                .isInstanceOf(com.xa.mass.server.error.ServerException.class);
        assertThatThrownBy(() -> directory.replaceProjectWorkerGroups("plain", "plain", List.of("g2")))
                .isInstanceOf(com.xa.mass.server.error.ServerException.class);
        assertThatThrownBy(() -> directory.replaceProjectWorkerGroups("default", "default", List.of("g1")))
                .isInstanceOf(com.xa.mass.server.error.ServerException.class);
        assertThatThrownBy(() -> directory.replaceProjectWorkerGroups("batch-checks", "batch-checks", List.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
