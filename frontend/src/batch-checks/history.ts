import type { CheckTask } from "./model";
import { checkTaskView, type BatchCheckTaskSource } from "./task-source";
import type { HistoryEntry, TaskHistorySource } from "@/task-history/source";

export type CheckExportSource = "runtime" | "archive" | null;

/** Returns true when a Storage HistoryEntry belongs to Batch Checks business input. */
export function isBatchCheckHistoryEntry(entry: HistoryEntry): boolean {
  return (
    entry.task.projectId === "batch-checks" &&
    entry.task.metadata["server.inputOwner"] === "batch-checks" &&
    entry.task.idleDisposition !== "PARK_WHEN_IDLE"
  );
}

/** Maps a Storage HistoryEntry into the scenario CheckTask model for unified display and export. */
export function historyEntryToCheckTask(entry: HistoryEntry): CheckTask {
  return checkTaskView({
    taskId: entry.taskId,
    createdAtMillis: entry.createdAtMillis,
    scoreBand: entry.scoreBand,
    task: entry.task,
    stats: entry.counts,
    retention: {
      phase: "RELEASED",
      terminatedAtMillis: entry.terminatedAtMillis,
      frozenAtMillis: entry.frozenAtMillis,
      expiresAtMillis: null,
      historyId: entry.historyId,
      historyExpiresAtMillis: entry.expiresAtMillis
    }
  });
}

/** Returns the archive historyId when a task's payloads have been released to Storage. */
export function archiveHistoryId(task?: CheckTask | null): string | undefined {
  if (!task || task.retention?.phase !== "RELEASED") return undefined;
  return task.retention.historyId ?? undefined;
}

/** Resolves whether CSV export should target Runtime, Storage archive, or is unavailable. */
export function resolveCheckExportSource(
  task: CheckTask,
  source: BatchCheckTaskSource,
  history?: TaskHistorySource
): CheckExportSource {
  if (task.state !== "terminal" || task.managed || !task.checkId) return null;
  if (task.retention?.phase === "RELEASED") {
    return task.retention.historyId && history ? "archive" : null;
  }
  return source.exportTask ? "runtime" : null;
}

/** Compact timestamp for dense table cells; full timestamp remains in title tooltip. */
export function compactTimestamp(value?: number | null): string {
  if (value == null || value === 0) return "—";
  const date = new Date(value);
  const pad = (n: number) => String(n).padStart(2, "0");
  return `${pad(date.getMonth() + 1)}-${pad(date.getDate())} ${pad(date.getHours())}:${pad(date.getMinutes())}`;
}
