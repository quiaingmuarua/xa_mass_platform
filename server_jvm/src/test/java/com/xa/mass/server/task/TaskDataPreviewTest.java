package com.xa.mass.server.task;

import com.xa.mass.kernel.task.TaskRuntime;
import com.xa.mass.kernel.task.TaskResourceCatalog;
import com.xa.mass.kernel.score.TaskItemScoreBandCore;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.error.ServerErrorCode;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class TaskDataPreviewTest {
    private static final com.xa.mass.server.task.access.TaskCaller CALLER = com.xa.mass.server.testing.TaskCallers.caller("proof", "admin");
    final TaskRuntime runtime = mock(TaskRuntime.class);
    final TaskResourceCatalog catalog = mock(TaskResourceCatalog.class);
    final TaskItemScoreBandCore scores = mock(TaskItemScoreBandCore.class);
    final TaskDataService service = new TaskDataService(runtime, catalog, new TaskItemMapper(), scores,
            new TaskItemOutcomeProperties(Map.of()), mock(com.xa.mass.workermatching.WorkerMatchingCatalog.class), mock(com.xa.mass.kernel.score.TaskScoreBandCore.class), new com.xa.mass.server.operation.OperationGuard(), com.xa.mass.server.testsupport.TaskRetentionFixtures.results(runtime, catalog, mock(com.xa.mass.kernel.score.TaskScoreBandCore.class), new com.xa.mass.server.operation.OperationGuard()),
            mock(com.xa.mass.server.project.ProjectDirectory.class));

    TaskDataPreviewTest() { com.xa.mass.server.testsupport.TaskRetentionFixtures.openData(runtime); }

    @Test void oneScanAndOneItemReadClampAnOversizedHashPageAndKeepFailures() {
        when(catalog.loadTaskAllocationDescriptors(List.of("task"))).thenReturn(Map.of("task",
                new TaskRuntime.TaskDescriptor("task", "g", TaskRuntime.TaskIdleDisposition.CLOSE_WHEN_IDLE,
                        Map.of("priority", "0", "maxRetryTimes", "3"), List.of(), null, Map.of())));
        var results = new LinkedHashMap<String, TaskRuntime.TaskItemResult>();
        for (int i = 0; i < 101; i++) results.put("m" + i, i == 0 ? TaskRuntime.TaskItemResult.failed() : TaskRuntime.TaskItemResult.succeeded("{}"));
        when(runtime.scanTaskItemResults("task", "0", 100)).thenReturn(new TaskRuntime.TaskItemResultPage("0", results));
        when(runtime.loadTaskItems(eq("task"), anyList())).thenReturn(Map.of());
        var preview = service.previewTaskResults(CALLER, "task");
        assertThat(preview.truncated()).isTrue(); assertThat(preview.results()).hasSize(100);
        assertThat(preview.results().getFirst().result().status().wireValue()).isEqualTo("failed");
        verify(runtime).scanTaskItemResults("task", "0", 100);
        verify(runtime).loadTaskItems(eq("task"), argThat(ids -> ids.size() == 100));
        verify(runtime, times(2)).loadTaskDataStates(List.of("task"));
        verifyNoMoreInteractions(runtime); verifyNoInteractions(scores);
        when(runtime.scanTaskItemResults("task", "0", 100)).thenReturn(new TaskRuntime.TaskItemResultPage("42", Map.of()));
        var sparse = service.previewTaskResults(CALLER, "task");
        assertThat(sparse.results()).isEmpty(); assertThat(sparse.truncated()).isTrue();
    }


}
