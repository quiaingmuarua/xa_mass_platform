package com.xa.mass.scenario.batchchecks;

import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.error.ServerErrorCode;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class BatchCheckAccessTest {
    @Test void refusesConfigurationBeforeStorageWhileCatalogRemainsDiscovery() {
        var tasks = mock(BatchCheckTaskService.class);
        var store = mock(BatchCheckConfigurationStore.class);
        var controller = new BatchCheckController(tasks, store, org.mockito.Mockito.mock(BatchCheckCredits.class));
        var operator = com.xa.mass.server.testing.TaskCallers.caller("outside1", "operator", "batch-checks");
        assertThatThrownBy(() -> controller.configuration(operator)).isInstanceOfSatisfying(ServerException.class,
                error -> assertThat(error.errorCode()).isEqualTo(ServerErrorCode.TASK_ACCESS_DENIED));
        assertThatThrownBy(() -> controller.saveConfiguration(operator, Map.of())).isInstanceOf(ServerException.class);
        verifyNoInteractions(store, tasks);
        controller.configuration(com.xa.mass.server.testing.TaskCallers.caller("admin123", "admin"));
        verify(store).view();
        controller.catalog();
        verify(tasks).catalog();
    }
}
