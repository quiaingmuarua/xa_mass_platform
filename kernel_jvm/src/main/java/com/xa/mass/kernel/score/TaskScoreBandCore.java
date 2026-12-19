package com.xa.mass.kernel.score;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.jspecify.annotations.Nullable;

public interface TaskScoreBandCore {

    int RUNNING_VISIBLE_TAG = 1;
    int PRE_REVIEW_TAG = 2;
    Set<Integer> VALID_POSITIVE_TAGS = Set.of(
            RUNNING_VISIBLE_TAG,
            PRE_REVIEW_TAG
    );
    long MUTABLE_SCORE_MIN = 1;
    long MIN_TIME_SLOT = 0;
    int TIME_SCALE = 10;
    long SLOT_MILLIS = 100;
    int MIN_SUFFIX = 0;
    int MAX_SUFFIX = 99;
    long SUFFIX_FACTOR = 100;
    long TIME_SLOT_FACTOR = 100_000_000_000L;
    long MAX_TIME_SLOT = 99_999_999_999L;
    long PAUSE_TIME_SLOT = MAX_TIME_SLOT;
    long MIN_TIME_MILLIS = 0;
    long MAX_TIME_MILLIS = MAX_TIME_SLOT * SLOT_MILLIS;
    long PAUSE_TIME_MILLIS = MAX_TIME_MILLIS;
    long DEFAULT_TAG_FACTOR = TIME_SLOT_FACTOR * SUFFIX_FACTOR;
    int MAX_TASK_SCORE_PREVIEW_LIMIT = 1000;
    int MAX_TASK_SCHEDULING_BATCH_SIZE = 100;
    long INITIAL_TIME_SLOT = 100;
    long INITIAL_TIME_MILLIS = INITIAL_TIME_SLOT * SLOT_MILLIS;
    long NORMAL_TIME_SLOT_MIN = INITIAL_TIME_SLOT + 1;
    long NORMAL_TIME_MIN_MILLIS = NORMAL_TIME_SLOT_MIN * SLOT_MILLIS;

    Map<String, @Nullable TaskScoreState> getScoreStates(
            List<String> taskIds
    );

    List<TaskScoreState> previewScoreStates(int limit);

    int countRunningTasks();

    Map<String, Long> acquireSchedulingTasks(int limit);

    /**
     * Observes RUNNING Tasks from the fixed INITIAL slot through the private idle park,
     * excluding PAUSE, in ascending score order. The read is independent of due time and
     * never mutates Score; malformed rows are skipped without a replacement read.
     */
    Map<String, Long> observeRunningTasksAscending(int limit);

    /**
     * Observes NORMAL RUNNING Tasks below the private idle park in ascending score order,
     * excluding INITIAL, idle park, PAUSE, PRE_REVIEW and TERMINAL. Current and future
     * coordinates are included, so the read is independent of due time; it never mutates
     * Score and skips malformed rows without a replacement read.
     */
    Map<String, Long> observeNormalRunningTasksAscending(int limit);

    Map<String, Long> filterInitialTaskScores(
            Map<String, Long> observedTaskScores
    );

    TaskScoreTransitionResult initializeScore(
            String taskId,
            int suffix,
            long leaseDurationMillis
    );

    TaskScoreTransitionResult startObservedPreReviewTask(
            String taskId,
            long observedPreReviewScore,
            int priority
    );

    Map<String, TaskScoreTransitionResult> promoteObservedInitialTasks(
            Map<String, Long> observedInitialScores
    );

    TaskScoreTransitionResult rewriteSameBandTimeMillis(
            String taskId,
            TaskScoreBand expectedBand,
            long targetTimeMillis
    );

    TaskScoreTransitionResult parkObservedIdleTask(
            String taskId,
            long observedScore
    );

    TaskScoreTransitionResult tryReleaseIdlePark(String taskId);

    TaskScoreTransitionResult closeScore(String taskId);

    TaskScoreTransitionResult closeObservedScore(
            String taskId,
            long observedScore
    );

    /** Conditional close of an idle RPC Task, fencing both future input and delayed Item initialization. */
    default TaskScoreTransitionResult retireParkedRpc(String taskId, long observedScore) {
        throw new com.xa.mass.kernel.KernelOperationNotImplementedException("TaskScoreBandCore", "retireParkedRpc");
    }

    /** Stable keyset traversal, including when the previous page has been deleted. */
    default TerminalTaskPage scanTerminalTasks(long terminatedBeforeMillis, String cursor, int limit) {
        throw new com.xa.mass.kernel.KernelOperationNotImplementedException("TaskScoreBandCore", "scanTerminalTasks");
    }

    /** Owner-qualified idle parks with stable keyset progress; corrupt rows consume the page budget. */
    default ParkedTaskPage scanParkedTasks(String cursor, int limit) {
        throw new com.xa.mass.kernel.KernelOperationNotImplementedException("TaskScoreBandCore", "scanParkedTasks");
    }

    /** Stable keyset traversal of all non-terminal Tasks (PRE_REVIEW, RUNNING_VISIBLE, PARKED, PAUSED). */
    default NonTerminalTaskPage scanNonTerminalTasks(String cursor, int limit) {
        throw new com.xa.mass.kernel.KernelOperationNotImplementedException("TaskScoreBandCore", "scanNonTerminalTasks");
    }

    record NonTerminalTaskPage(List<TaskScoreState> tasks, String nextCursor, int scannedCount) {
        public NonTerminalTaskPage { tasks = List.copyOf(tasks); }
    }

    record ParkedTaskPage(List<TaskScoreState> tasks, String nextCursor, int scannedCount) {
        public ParkedTaskPage { tasks = List.copyOf(tasks); }
    }

    record TerminalTaskPage(List<TaskScoreState> tasks, String nextCursor) {
        public TerminalTaskPage { tasks = List.copyOf(tasks); }
    }

    TaskScoreTransitionResult releaseObservedScoreHold(
            String taskId,
            long observedHoldScore
    );

    enum TaskScoreBand {
        PRE_REVIEW("pre_review"),
        RUNNING_VISIBLE("running_visible"),
        TERMINAL("terminal");

        private final String wireValue;

        TaskScoreBand(String wireValue) {
            this.wireValue = wireValue;
        }

        public String wireValue() {
            return wireValue;
        }
    }

    enum TaskScoreTransitionStatus {
        TRANSITIONED("transitioned"),
        NOOP("noop"),
        STALE("stale"),
        INVALID("invalid");

        private final String wireValue;

        TaskScoreTransitionStatus(String wireValue) {
            this.wireValue = wireValue;
        }

        public String wireValue() {
            return wireValue;
        }
    }

    record TaskScoreState(
            String taskId,
            long score,
            TaskScoreBand band,
            @Nullable Long timeMillis,
            @Nullable Integer suffix
    ) {
        public TaskScoreState {
            Objects.requireNonNull(taskId, "taskId");
            Objects.requireNonNull(band, "band");
        }

        public @Nullable Long terminatedAtMillis() {
            return band == TaskScoreBand.TERMINAL ? Math.negateExact(score) : null;
        }

        public boolean isInitial() {
            return band == TaskScoreBand.RUNNING_VISIBLE
                    && timeMillis != null
                    && suffix != null
                    && timeMillis == INITIAL_TIME_MILLIS
                    && suffix >= MIN_SUFFIX
                    && suffix <= MAX_SUFFIX;
        }

        public boolean isIdleParked() {
            return band == TaskScoreBand.RUNNING_VISIBLE
                    && timeMillis != null && suffix != null
                    && timeMillis == MAX_TIME_MILLIS - SLOT_MILLIS
                    && suffix == MAX_SUFFIX;
        }

    }

    record TaskScoreTransitionResult(
            TaskScoreTransitionStatus status,
            @Nullable Long score
    ) {
        public TaskScoreTransitionResult {
            Objects.requireNonNull(status, "status");
        }
    }
}
