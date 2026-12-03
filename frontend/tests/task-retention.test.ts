import { FundedBatchCheckSource, approveCheck } from "./batch-check-credit-fixture";
import { expect, it } from "vitest";
import { MockUserDirectorySource } from "@/user-directory-source";

import { MockMessageTaskSource } from "@/message-campaigns/mock-task-source";
import { taskRetentionSchema, retentionLabel } from "@/task-management/retention";
import { ADMIN, OPERATOR_A as A } from "./identity-fixture";

it("freezes Messages receipts and changes execution identity only after purge", async () => {
  let now = 2000000000000;
  const source = new MockMessageTaskSource(
    new MockUserDirectorySource(),
    [],
    () => now
  );
  const input = {
    requestId: "retention",
    appId: "demo",
    name: "retained",
    recipientCountry: "CN" as const,
    senderCountry: null,
    body: "{}"
  };
  const first = await source.createTask(A, input);
  await source.importRecipients(A, first.taskId, "+8613800000001");
  await source.approveTask(A, first.taskId, 1);
  await source.demonstrate(ADMIN, first.taskId, "complete");
  const closed = await source.loadTask(A, first.taskId);
  expect(closed.task.retention?.terminatedAtMillis).toBe(now);
  now += 1000;
  await source.demonstrate(ADMIN, first.taskId, "delivered");
  await source.closeTask(A, first.taskId);
  expect(
    (await source.loadTask(A, first.taskId)).task.retention?.terminatedAtMillis
  ).toBe(now - 1000);
  await expect(source.runRetention(A, first.taskId)).rejects.toMatchObject({
    status: 403
  });
  expect(await source.runRetention(ADMIN, first.taskId)).toBe("unchanged");
  now += 3600000;
  expect(await source.runRetention(ADMIN, first.taskId)).toBe("archived");
  expect(await source.createTask(A, input)).toEqual(first);
  await expect(source.demonstrate(ADMIN, first.taskId, "read")).rejects.toThrow("冻结");
  const archived = await source.loadTask(A, first.taskId);
  expect(archived.results).toEqual([]);
  const historyId = archived.task.retention!.historyId!;
  expect(
    (await source.history.preview(A, historyId, "messages")).results[0].status
  ).toBe("DELIVERED");
  expect(retentionLabel(taskRetentionSchema.parse(archived.task.retention))).toBe(
    "结果已归档"
  );
  now += 7 * 86400000;
  expect(await source.runRetention(ADMIN, first.taskId)).toBe("purged");
  await expect(source.loadTask(A, first.taskId)).rejects.toThrow();
  expect((await source.history.preview(A, historyId, "messages")).results).toHaveLength(
    1
  );
  expect((await source.createTask(A, input)).taskId).not.toBe(first.taskId);
  now += 24 * 86400000;
  await expect(source.history.get(A, historyId)).rejects.toThrow("到期");
});

it("keeps Batch Checks statistics and CSV after archive and removes the creation association at expiry", async () => {
  let now = 2000000000000;
  const source = new FundedBatchCheckSource(new MockUserDirectorySource(), () => now);
  const input = {
    requestId: "retention",
    checkId: "app-a-registration",
    country: "CN" as const
  };
  const first = await source.createTask(A, input);
  await source.importSeeds(A, first.taskId, new Blob(["+8613800000001"]));
  await approveCheck(source, A, first.taskId, 1);
  await source.completeTask(ADMIN, first.taskId);
  const before = await source.loadTask(A, first.taskId);
  now += 3600000;
  expect(await source.runRetention(ADMIN, first.taskId)).toBe("archived");
  const after = await source.loadTask(A, first.taskId);
  expect(after.results).toEqual([]);
  const historyId = after.task.retention!.historyId!;
  expect((await source.history.preview(A, historyId, "batch-checks")).results).toEqual(
    before.results
  );
  expect(after.task.totalCount).toBe(before.task.totalCount);
  expect(after.task.succeededCount).toBe(before.task.succeededCount);
  await expect(source.exportTask(A, first.taskId, "all")).rejects.toThrow("历史");
  expect(
    (await source.history.export(A, historyId, "batch-checks", "all")).fileName
  ).toContain("all");
  expect(await source.createTask(A, input)).toEqual(first);
  now += 7 * 86400000;
  expect(await source.runRetention(ADMIN, first.taskId)).toBe("purged");
  expect(
    (await source.listTasks(A)).tasks.some((task) => task.taskId === first.taskId)
  ).toBe(false);
  expect((await source.createTask(A, input)).taskId).not.toBe(first.taskId);
  expect((await source.history.get(A, historyId)).taskId).toBe(first.taskId);
});

it("parses PURGED retention phase and formats RPC purge-only retention labels", () => {
  const pendingRpc = taskRetentionSchema.parse({
    phase: "OPEN",
    terminatedAtMillis: 1_700_000_000_000,
    frozenAtMillis: null,
    expiresAtMillis: 1_700_003_600_000,
    historyId: null,
    historyExpiresAtMillis: null
  });
  expect(retentionLabel(pendingRpc, "rpc")).toBe("待清理");
  expect(retentionLabel(pendingRpc, "finite")).toBe("收尾中");

  const purgedRpc = taskRetentionSchema.parse({
    phase: "PURGED",
    terminatedAtMillis: 1_700_000_000_000,
    frozenAtMillis: null,
    expiresAtMillis: 1_700_003_600_000,
    historyId: null,
    historyExpiresAtMillis: null
  });
  expect(retentionLabel(purgedRpc, "rpc")).toBe("已清理");
  expect(retentionLabel(purgedRpc, "finite")).toBe("已清理");
});
