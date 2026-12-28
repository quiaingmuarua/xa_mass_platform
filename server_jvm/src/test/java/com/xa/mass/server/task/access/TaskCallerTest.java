package com.xa.mass.server.task.access;

import com.xa.mass.kernel.task.TaskRuntime;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.project.ProjectDefinition;
import com.xa.mass.server.task.directory.TaskAttribution;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class TaskCallerTest {
    private final com.xa.mass.server.user.UserDirectory directory = com.xa.mass.server.testing.TaskCallers.directory(
            new com.xa.mass.server.user.UserDirectory.User("outside1", "Outside", "operator", List.of("messages")),
            new com.xa.mass.server.user.UserDirectory.User("1001", "A", "operator", List.of("messages")));
    private TaskRuntime.TaskDescriptor task(String project, String owner, String input) {
        return new TaskRuntime.TaskDescriptor("t", "g", TaskRuntime.TaskIdleDisposition.CLOSE_WHEN_IDLE,
                Map.of("priority", "0", "maxRetryTimes", "3"), List.of(), null,
                new TaskAttribution(project, 123, owner).stamp(Map.of(TaskCaller.INPUT_OWNER, input)));
    }
    @Test void admitsOnlyDirectoryAccessKeysAndNeverAnInternalIdentity() {
        var caller = directory.authenticate(com.xa.mass.server.testing.TaskCallers.devKey("outside1"));
        assertThat(caller.userId()).isEqualTo("outside1");
        assertThat(caller.isService()).isFalse();
        assertThat(caller.selectUser(null)).isEqualTo("outside1");
        for (String key : new String[]{null, "", "xak_dev_1002", "xak_dev_outside1 ", " xak_dev_outside1", "XAK_DEV_outside1", "xak_dev"})
            assertThatThrownBy(() -> directory.authenticate(key))
                    .isInstanceOfSatisfying(ServerException.class, error -> assertThat(error.errorCode()).isEqualTo(ServerErrorCode.UNAUTHENTICATED));
        assertThatThrownBy(() -> caller.selectUser("***"))
                .isInstanceOfSatisfying(ServerException.class, error -> assertThat(error.errorCode()).isEqualTo(ServerErrorCode.INVALID_TASK_DATA_REQUEST));
    }
    @Test void ownershipAndInputAuthorityAreIndependentAndServiceAccessIsProjectBounded() {
        var own = com.xa.mass.server.testing.TaskCallers.caller("1001", "operator", "messages", "example");
        var descriptor = task("messages", "1001", "messages");
        own.requireTask(descriptor);
        assertThatThrownBy(() -> own.requireInput(descriptor, TaskCaller.RAW_INPUT))
                .isInstanceOfSatisfying(ServerException.class, error -> assertThat(error.errorCode()).isEqualTo(ServerErrorCode.TASK_OPERATION_NOT_SUPPORTED));
        assertThatThrownBy(() -> com.xa.mass.server.testing.TaskCallers.caller("1002", "operator", "messages", "example").requireTask(descriptor))
                .isInstanceOfSatisfying(ServerException.class, error -> assertThat(error.errorCode()).isEqualTo(ServerErrorCode.TASK_ACCESS_DENIED));
        assertThatThrownBy(() -> own.selectUser("1002")).isInstanceOf(ServerException.class);
        com.xa.mass.server.testing.TaskCallers.caller("1000", "admin").requireTask(descriptor);
        var service = TaskCaller.forProjectService(ProjectDefinition.targeted("example", List.of("g"), null));
        service.requireInput(task("example", null, "example"), "example");
        assertThatThrownBy(service::requirePlatformManagement).isInstanceOf(ServerException.class);
        assertThatThrownBy(() -> service.requireTask(descriptor)).isInstanceOf(ServerException.class);
        assertThatThrownBy(() -> own.requireTask(task("example", null, "example"))).isInstanceOf(ServerException.class);
    }
}
