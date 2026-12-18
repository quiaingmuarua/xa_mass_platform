import type { Channel, Declarations, Instance, Listing } from "./data";
import { hosts } from "./data";
export interface Edit {
  type: "channels" | "instances" | "models";
  host?: string;
  id?: string;
  channel?: string;
}
const validId = (s: string) => /^[a-zA-Z0-9_-]{1,64}$/.test(s);
const validModel = (s: string) =>
  s.length <= 128 &&
  s
    .split("/")
    .every((part) => part !== "." && part !== ".." && /^[a-zA-Z0-9_.-]+$/.test(part));
function check(ok: unknown, message: string): asserts ok {
  if (!ok) throw new Error(message);
}
export function changeChannel(
  data: Declarations,
  c: Channel,
  edit: Edit,
  remove = false
) {
  const prior = data.channels.find((x) => x.host === c.host && x.id === c.id);
  const used = data.instances.filter((x) => x.host === c.host && x.channel === c.id);
  check(
    hosts.includes(c.host) && validId(c.id),
    "请使用 1–64 位字母、数字、下划线或短横线作为渠道 ID"
  );
  check(
    edit.id ? prior && edit.host === c.host && edit.id === c.id : !prior,
    "当前 Host 内的渠道 ID 必须唯一"
  );
  if (!remove) {
    const url = URL.canParse(c.endpoint) ? new URL(c.endpoint) : null;
    check(
      url &&
        !url.username &&
        !url.password &&
        !url.search &&
        !url.hash &&
        url.pathname.endsWith("/v1/messages") &&
        (url.protocol === "https:" ||
          (url.protocol === "http:" &&
            url.hostname === "127.0.0.1" &&
            url.port &&
            url.pathname === "/v1/messages")),
      "请填写 HTTPS 或本机回环的 Messages 地址，不能包含凭据或查询参数"
    );
    const entries = Object.entries(c.mapping);
    check(
      entries.length > 0 &&
        entries.length <= 100 &&
        entries.every(([k, v]) => validModel(k) && validModel(v)),
      "请填写 1–100 组有效模型名，分段名称可用 / 分隔"
    );
    check(
      entries.every(([, v]) => !Object.hasOwn(c.mapping, v) || c.mapping[v] === v),
      "上游名称不能继续映射到其他模型"
    );
  }
  const blocked = used.filter(
    (p) => remove || p.models.some((id) => !Object.hasOwn(c.mapping, id))
  );
  check(
    !blocked.length,
    "以下实例仍在使用该渠道或映射，请先调整实例 " + blocked.map((p) => p.id).join("、")
  );
  const channels = data.channels.filter((x) => x !== prior);
  if (!remove) channels.push(c);
  return { ...data, channels };
}
export function changeInstance(
  data: Declarations,
  p: Instance,
  edit: Edit,
  remove = false
) {
  const prior = data.instances.find((x) => x.host === p.host && x.id === p.id);
  check(
    hosts.includes(p.host) && validId(p.id),
    "请使用 1–64 位字母、数字、下划线或短横线作为实例 ID"
  );
  check(
    edit.id ? prior && edit.host === p.host && edit.id === p.id : !prior,
    "当前 Host 内的实例 ID 必须唯一"
  );
  if (remove) return { ...data, instances: data.instances.filter((x) => x !== prior) };
  const route = data.channels.find((c) => c.host === p.host && c.id === p.channel);
  check(route || (!p.channel && prior?.channel === ""), "请选择当前 Host 的 API 渠道");
  check(
    p.models.length &&
      p.models.every((m) =>
        route ? Object.hasOwn(route.mapping, m) : prior?.models.includes(m)
      ),
    "至少选择一个有效模型"
  );
  const occupied = data.instances
    .filter((x) => x.host === p.host && x !== prior)
    .reduce((a, x) => a + x.count, 0);
  check(
    Number.isInteger(p.count) && p.count > 0 && p.count + occupied <= 15000,
    "并发预算必须为正整数，每台 Host 合计最多 15000"
  );
  check(
    p.credential &&
      !data.instances.some((x) => x !== prior && x.credential === p.credential),
    "请选择一份独立的模拟凭据"
  );
  return {
    ...data,
    instances: prior
      ? data.instances.map((x) => (x === prior ? p : x))
      : [...data.instances, p]
  };
}
export function changeListing(
  data: Declarations,
  m: Listing,
  edit: Edit,
  preferred: boolean
) {
  const prior = data.models.find((x) => x.id === m.id);
  check(!edit.id || m.id === edit.id, "模型 ID 不可修改");
  check(edit.id || !prior?.listed, "模型已上架");
  const ids = [m.id, ...m.aliases];
  check(
    ids.every(validModel) && new Set(ids).size === ids.length,
    "请填写有效且互不重复的模型名及别名"
  );
  check(
    !m.maker || validId(m.maker),
    "厂商标识仅支持 1–64 位字母、数字、下划线或短横线"
  );
  const taken = new Set(
    data.models
      .filter((x) => x !== prior && x.listed)
      .flatMap((x) => [x.id, ...x.aliases])
  );
  check(
    ids.every((id) => !taken.has(id)),
    "模型 ID 或别名已由其他在架模型使用"
  );
  check(m.listed || data.defaultModel !== m.id, "请先选择其他默认模型，再下架当前模型");
  return {
    ...data,
    models: prior ? data.models.map((x) => (x === prior ? m : x)) : [...data.models, m],
    defaultModel: m.listed && preferred ? m.id : data.defaultModel
  };
}
