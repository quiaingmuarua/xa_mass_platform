"use strict";
const $ = (id) => document.getElementById(id);
const results = {
    completed: "已完成",
    exhausted: "额度不足",
    unauthorized: "认证失败",
    model_denied: "模型无权",
    unknown_model: "未知模型",
    rate_limit: "临时限流",
    busy: "容量已满",
    before_error: "扣减前失败",
    after_error: "扣减后失败",
    disconnect: "首段前断开",
    timeout: "超时",
    stream_drop: "中途断流",
    stream_error: "流式错误",
    missing_final_usage: "流式缺少最终用量",
    cache_read: "报告缓存读取",
    cancelled: "取消",
    interrupted: "中断"
};
const windows = { "5h": "5 小时", "1d": "每日", "7d": "每周" };
const icons = {
    moon: "M20 14a9 9 0 0 1-10-10 9 9 0 1 0 10 10Z",
    sun: "M12 2v2m0 16v2M2 12h2m16 0h2M5 5l1 1m12 12 1 1M5 19l1-1M18 6l1-1M17 12a5 5 0 1 1-10 0 5 5 0 0 1 10 0Z",
    copy: "M9 9h11v12H9zM5 15H3V3h11v2"
};
function icon(id) {
    return (
        '<svg aria-hidden="true" width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linejoin="round" stroke-linecap="round"><path d="' +
        icons[id] +
        '"/></svg>'
    );
}
let data,
    selected = "pro-a",
    page = 1,
    tab = "quota",
    outcome = [],
    timer,
    polling,
    dirty = false,
    running;
const current = () => data.accounts.find((a) => a.id === selected);
const money = (n) => n.toLocaleString("en-US");
const badge = (msg, tone) => '<span class="badge ' + tone + '">' + msg + "</span>";
const stamp = (s) => s.slice(0, 19).replace("T", " ");
const ms = (n) =>
    n === null ? "—" : n < 1000 ? Math.round(n) + " ms" : (n / 1000).toFixed(2) + " s";
const metric = (label, n, hint = "") =>
    '<div class="metric"><small>' +
    label +
    "</small><strong>" +
    money(n) +
    "<em>" +
    hint +
    "</em></strong></div>";
const apiKey = (id) => "sk-fake-" + id;
function toast(msg) {
    clearTimeout(timer);
    $("toast").textContent = msg;
    $("toast").hidden = false;
    timer = setTimeout(() => ($("toast").hidden = true), 3000);
}
async function copy(text) {
    try {
        await navigator.clipboard.writeText(text);
        toast("已复制");
    } catch {
        toast("请手动选择并复制");
    }
}
function theme(dark) {
    document.documentElement.classList.toggle("dark", dark);
    $("theme").innerHTML = icon(dark ? "sun" : "moon");
}
function modal(title, html) {
    $("title").textContent = title;
    $("content").innerHTML = html;
    $("modal").showModal();
}
function rail(pct) {
    return (
        '<progress class="rail ' +
        (pct <= 5 ? "empty" : pct <= 20 ? "low" : "") +
        '" value="' +
        pct +
        '" max="100" aria-label="剩余额度"></progress>'
    );
}
const pct = (w) => Math.round((w.remaining / w.limit) * 100);
function track(w) {
    return w
        ? '<span class="track">' + rail(pct(w)) + "<span>" + pct(w) + "%</span></span>"
        : '<span class="muted">—</span>';
}
function status(a) {
    if (a.id === "invalid") return badge("失效", "red");
    if (a.fault !== "normal") return badge(a.once ? "待注入" : "故障中", "amber");
    if (a.quota.balance === 0 || a.quota.rate_limits?.some((w) => !w.remaining))
        return badge("已耗尽", "red");
    if (a.quota.balance <= 20 || a.quota.rate_limits?.some((w) => pct(w) <= 20))
        return badge("余量低", "amber");
    return badge("正常", "green");
}
function roster() {
    // Only preset identities and bounded numerical observations are interpolated.
    const rows = data.accounts
        .map((a, i) => {
            const limits = a.quota.rate_limits ?? [];
            return (
                '<button class="account" data-account="' +
                a.id +
                '" aria-pressed="' +
                (selected === a.id) +
                '">' +
                '<span class="who"><b class="' +
                ["", "teal", "teal", "", "gold", "", "pink", "pink"][i] +
                '">' +
                ["∞", "A", "B", "M", "¥", "F", "0", "×"][i] +
                "</b>" +
                a.name +
                "</span>" +
                track(limits[0]) +
                track(limits[1]) +
                "<span>" +
                (a.quota.balance ?? "—") +
                "</span><span>" +
                (a.stats.active || 0) +
                "</span>" +
                status(a) +
                "</button>"
            );
        })
        .join("");
    const root = $("accounts");
    if (root.source !== rows) {
        const focused = document.activeElement.dataset.account;
        root.innerHTML = rows;
        root.source = rows;
        if (focused)
            root.querySelector('[data-account="' + focused + '"]')?.focus({
                preventScroll: true
            });
    }
}
function inspect(reset = false) {
    const a = current(),
        s = a.stats;
    $("account").textContent = a.name;
    $("video-account").textContent = " · " + a.name;
    $("video-base").textContent = location.origin + "/api/v3";
    $("create-video").disabled = ["free","invalid","exhausted"].includes(selected);
    $("video-mode").disabled = $("create-video").disabled;
    if(reset) $("video-mode").value = data.videos.modes[selected] || "normal";
    const video = data.videos.recent.find((task)=>task.account===selected);
    $("video-recent").textContent = video ? video.id+" · "+video.model+" · "+video.status : "最近 20 条中无该账号任务";
    if (video?.status === "succeeded") {
        const link = document.createElement("a");
        link.href="/demo.mp4";
        link.textContent=" 下载模拟视频";
        link.download="demo.mp4";
        $("video-recent").append(link);
    }
    $("defaults").disabled = a.id === "invalid";
    $("key").textContent = apiKey(a.id);
    $("models").innerHTML = a.models.map((m) => "<span>" + m + "</span>").join("");
    $("change").textContent =
        "执行 " +
        (s.executed || 0) +
        " · 扣减 " +
        (s.charged || 0) +
        " · 人工调整 " +
        a.adjustments +
        " · 峰值 " +
        (s.peak || 0);
    if (reset) {
        const fields = $("behavior").elements;
        for (const name of ["firstMs", "intervalMs", "chunks"])
            fields[name].value = a.timing[name] ?? "";
        fields.fault.value = a.fault;
        fields.frequency.value = a.once ? "once" : "always";
        fields.tool.checked = a.tool;
        dirty = false;
        $("choose").replaceChildren(
            ...(a.models.length ? a.models : Object.keys(data.models)).map(
                (m) => new Option(m, m)
            )
        );
        if (!running) $("reply").textContent = "使用固定测试消息，按模型扣减模拟额度。";
        cost();
    }
    if (!dirty) $("behavior").elements.fault.value = a.fault;
    for (const item of document.querySelectorAll("[data-tab]")) {
        item.disabled = a.id === "invalid" && item.dataset.tab === "behavior";
        item.classList.toggle("chosen", item.dataset.tab === tab);
        $(item.dataset.tab).hidden = item.dataset.tab !== tab;
    }
    let html = "";
    for (const w of a.quota.rate_limits || []) {
        const minutes = Math.ceil(
            (Date.parse(w.reset_at) - Date.parse(data.real)) / 60000
        );
        html +=
            '<div class="window"><div class="line"><span>' +
            windows[w.window] +
            "额度</span><strong>剩余 " +
            w.remaining +
            " / " +
            w.limit +
            "</strong></div>" +
            rail(pct(w)) +
            "<small>已用 " +
            w.used +
            " · " +
            Math.floor(minutes / 60) +
            "h " +
            (minutes % 60) +
            "m 后重置 · " +
            stamp(w.reset_at).slice(5) +
            " UTC</small>" +
            '<div class="buttons">' +
            [20, 5, 0, 100]
                .map(
                    (n) =>
                        '<button data-window="' +
                        w.window +
                        '" data-left="' +
                        Math.floor((w.limit * n) / 100) +
                        '">' +
                        (n === 100 ? "恢复" : n === 0 ? "耗尽" : "剩余 " + n + "%") +
                        "</button>"
                )
                .join("") +
            "</div></div>";
    }
    if (a.quota.mode === "balance")
        html =
            '<div class="window"><div class="line"><span>可用余额</span><strong>' +
            money(a.quota.balance) +
            " 单位</strong></div>" +
            rail(Math.min(100, a.quota.balance)) +
            "<small>参考金额 " +
            a.quota.reference +
            ' 模拟单位</small><div class="buttons"><button data-money="balance">设置余额</button>' +
            '<button data-money="recharge">充值</button></div></div>';
    $("quota").innerHTML = html
        ? html + '<button id="restore">恢复账号全部额度</button>'
        : "<p>" +
          (a.id === "invalid"
              ? "此密钥用于模拟认证失败。所有模型请求都将收到 HTTP 401。"
              : "此账号没有额度上限，按模型记录每次模拟消耗。") +
          "</p>";
}
function cost() {
    const m = data.models[$("choose").value];
    if (m)
        $("cost").textContent =
            "每次扣减 " +
            m.cost +
            " 单位 · 首段 " +
            (current().timing.firstMs ?? m.firstMs) +
            " ms · 共 " +
            (current().timing.chunks ?? m.chunks) +
            " 个增量";
}
function renderHistory() {
    const filtered = data.recent.filter(
        (r) =>
            (!$("byAccount").value || (r.account ?? "-") === $("byAccount").value) &&
            (!$("byResult").value || r.result === $("byResult").value)
    );
    const pages = Math.max(1, Math.ceil(filtered.length / 10));
    page = Math.min(page, pages);
    $("page").textContent = page + " / " + pages;
    $("prev").disabled = page === 1;
    $("next").disabled = page === pages;
    $("retained").textContent = filtered.length + " / " + data.recent.length;
    outcome = filtered.slice((page - 1) * 10, page * 10);
    const html =
        outcome
            .map((r, i) => {
                const values = [
                    r.time.slice(11, 19),
                    data.accounts.find((a) => a.id === r.account)?.name ?? "—",
                    r.model ?? "—",
                    r.stream === null ? "—" : r.stream ? "SSE" : "JSON",
                    r.input + " / " + r.output,
                    ms(r.firstMs),
                    ms(r.durationMs),
                    r.charged,
                    badge(
                        results[r.result] ?? "请求无效",
                        r.result === "completed" ? "green" : r.charged ? "red" : "amber"
                    )
                ];
                return (
                    '<tr tabindex="0" data-index="' +
                    i +
                    '">' +
                    values.map((v) => "<td>" + v + "</td>").join("") +
                    "</tr>"
                );
            })
            .join("") ||
        '<tr><td colspan="9">' +
            (data.recent.length
                ? "没有匹配的请求"
                : "暂无请求。选择账号，打开「调用测试」即可发送第一条消息。") +
            "</td></tr>";
    if ($("recent").source !== html) {
        $("recent").innerHTML = html;
        $("recent").source = html;
    }
}
function render(reset = false) {
    const s = data.stats;
    $("metrics").innerHTML =
        metric("对话请求", (s.finished || 0) + (s.active || 0)) +
        metric("已执行", s.executed || 0, "拒绝 " + (s.rejected || 0)) +
        metric("已完成", s.completed || 0) +
        metric("当前在途", s.active || 0, "/ " + data.capacity) +
        metric("累计扣减", s.charged || 0, "模拟单位");
    $("real").textContent = stamp(data.real);
    $("virtual").textContent = stamp(data.virtual);
    $("offset").textContent = "+" + data.hours + " h";
    if ($("byAccount").options.length === 1) {
        $("count").textContent = data.accounts.length;
        $("byAccount").append(
            ...data.accounts.map((a) => new Option(a.name, a.id)),
            new Option("未知账号", "-")
        );
        $("byResult").append(
            ...Object.entries(results).map(([k, v]) => new Option(v, k))
        );
    }
    $("reset").disabled = !!s.active;
    roster();
    inspect(reset);
    renderHistory();
}
async function refresh(reset = false) {
    if (document.hidden) return;
    if (polling && !reset) return;
    polling?.abort();
    const controller = (polling = new AbortController());
    try {
        const response = await fetch("/control/state", {
            signal: controller.signal,
            cache: "no-store"
        });
        if (!response.ok) throw Error();
        const snapshot = await response.json();
        if (controller.signal.aborted) return;
        reset = reset || !data;
        data = snapshot;
        $("health").className = "badge green";
        $("health").textContent = "运行中";
        render(reset);
    } catch {
        if (!controller.signal.aborted) {
            $("health").className = "badge red";
            $("health").textContent = "连接失败";
        }
    } finally {
        if (controller === polling) polling = null;
    }
}
async function apply(action, body) {
    try {
        const response = await fetch("/control/" + action, {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            body: JSON.stringify(body)
        });
        if (!response.ok)
            throw Error(
                response.status === 409 ? "请先结束在途请求" : "请检查操作和数值范围"
            );
        toast("设置已更新");
        await refresh(true);
    } catch (e) {
        toast(e.message);
    }
}
$("video-mode").onchange = () => apply("video", {account:selected, mode:$("video-mode").value});
$("create-video").onclick = async () => {
    try {
        const response = await fetch("/api/v3/contents/generations/tasks", {
            method:"POST", headers:{"Content-Type":"application/json",Authorization:"Bearer "+apiKey(selected)},
            body:JSON.stringify({model:"fake-seedance",content:[{type:"text",text:"Demo"}]})
        });
        if (!response.ok) throw Error();
        await refresh();
    } catch {toast("当前模拟账号无法生成视频");}
};
function ask(action, title, max, initial) {
    modal(
        title,
        '<form id="amount-form"><label>' +
            (action === "advance" ? "所有账号向前推进的小时数" : "模拟单位") +
            '<input name="amount" type="number" required min="' +
            (action === "advance" ? 1 : 0) +
            '" max="' +
            max +
            '" value="' +
            initial +
            '"></label><button class="primary">确认</button></form>'
    );
    $("amount-form").onsubmit = (e) => {
        e.preventDefault();
        const amount = Number(e.currentTarget.elements.amount.value);
        $("modal").close();
        apply(
            action,
            action === "advance" ? { hours: amount } : { account: selected, amount }
        );
    };
}
$("accounts").onclick = (e) => {
    const id = e.target.closest("[data-account]")?.dataset.account;
    if (!id || running) return;
    selected = id;
    tab = "quota";
    inspect(true);
    roster();
    if (matchMedia("(max-width:980px)").matches)
        document.querySelector(".inspector").scrollIntoView({ behavior: "smooth" });
};
document.querySelector(".tabs").onclick = (e) => {
    if (e.target.dataset.tab) {
        tab = e.target.dataset.tab;
        inspect();
        cost();
    }
};
document.querySelector(".advance").onclick = (e) => {
    if (e.target.dataset.hours)
        apply("advance", { hours: Number(e.target.dataset.hours) });
};
$("custom").onclick = () => ask("advance", "推进模拟业务时间", 876000, 5);
$("defaults").onclick = () => apply("defaults", { account: selected });
$("reset").onclick = () => {
    if (confirm("重置全部账号、额度、时钟、故障和本次统计？")) apply("reset", {});
};
$("quota").onclick = (e) => {
    const { window: period, left, money: action } = e.target.dataset;
    if (period)
        apply("window", { account: selected, window: period, remaining: Number(left) });
    if (action)
        ask(action, action === "balance" ? "设置余额" : "模拟充值", 1000000000, 100);
    if (e.target.id === "restore") apply("restore", { account: selected });
};
$("behavior").oninput = () => (dirty = true);
$("behavior").onsubmit = (e) => {
    e.preventDefault();
    const fields = new FormData(e.target),
        body = {
            account: selected,
            once: fields.get("frequency") === "once",
            tool: fields.has("tool"),
            fault: fields.get("fault")
        };
    for (const name of ["firstMs", "intervalMs", "chunks"])
        body[name] = fields.get(name) === "" ? null : Number(fields.get(name));
    apply("behavior", body);
};
$("choose").onchange = cost;
$("try").onsubmit = async (e) => {
    e.preventDefault();
    if (running) return;
    const stream = $("stream").checked,
        model = $("choose").value;
    running = new AbortController();
    $("cancel").hidden = false;
    $("send").disabled = true;
    const out = $("reply");
    out.textContent = "等待响应…";
    try {
        const response = await fetch("/v1/messages", {
            method: "POST",
            signal: running.signal,
            headers: {
                "Content-Type": "application/json",
                "x-api-key": apiKey(selected),
                "anthropic-version": "2023-06-01"
            },
            body: JSON.stringify({
                model,
                stream,
                max_tokens: 256,
                messages: [{ role: "user", content: "test" }]
            })
        });
        if (!response.ok)
            throw Error("HTTP " + response.status + " · 请在最近对话请求中查看实际扣减");
        if (!stream) {
            out.textContent = (await response.json()).content[0].text;
            return;
        }
        const reader = response.body.pipeThrough(new TextDecoderStream()).getReader();
        let rest = "",
            done = false;
        out.textContent = "";
        while (true) {
            const item = await reader.read();
            if (item.done) break;
            rest += item.value;
            const frames = rest.split("\n\n");
            rest = frames.pop();
            for (const frame of frames) {
                const event = JSON.parse(frame.split("\ndata: ")[1]);
                if (event.type === "content_block_delta")
                    out.textContent += event.delta.text;
                if (event.type === "message_stop") done = true;
                if (event.type === "error") throw Error("流式错误");
            }
        }
        if (!done) throw Error("终态前断流");
    } catch (error) {
        out.textContent = running.signal.aborted ? "已停止接收" : error.message;
    } finally {
        running = null;
        $("cancel").hidden = true;
        $("send").disabled = false;
        refresh();
    }
};
$("cancel").onclick = () => running?.abort();
$("recent").onclick = (e) => {
    const row = e.target.closest("[data-index]");
    if (!row) return;
    const r = outcome[row.dataset.index];
    const values = {
        "请求 ID": r.id,
        模拟账号: r.account ?? "—",
        模型: r.model ?? "—",
        现实结束时间: stamp(r.time),
        业务结束时间: stamp(r.virtual),
        耗时: ms(r.durationMs),
        实际执行: r.charged ? "是" : "否",
        扣减: r.charged + " 单位",
        "模拟输入 / 输出": r.input + " / " + r.output,
        结果: results[r.result] || "请求无效"
    };
    modal(
        "请求详情",
        Object.entries(values)
            .map(
                ([name, v]) =>
                    '<div class="line">' + name + "<code>" + v + "</code></div>"
            )
            .join("")
    );
};
$("recent").onkeydown = (e) => {
    if (e.key === "Enter") e.target.click();
};
$("byAccount").onchange = $("byResult").onchange = () => {
    page = 1;
    renderHistory();
};
$("prev").onclick = () => {
    page--;
    renderHistory();
};
$("next").onclick = () => {
    page++;
    renderHistory();
};
$("close").onclick = () => $("modal").close();
$("guide").onclick = () => {
    const model = current().models[0] ?? "fake-flash";
    modal(
        "接入示例",
        '<p>使用当前模拟账号。仅在本机运行，所有额度均为模拟单位。</p><b>Anthropic Python SDK</b><pre id="code"></pre><button id="example">复制示例</button><b>Magpie 自定义上游</b><p>Anthropic Base URL</p><code>' +
            location.origin +
            "</code><p>Balance URL</p><code>" +
            location.origin +
            "/v1/usage</code><p>第三方客户端可能将模拟单位显示为金额。</p>"
    );
    $("code").textContent =
        'from anthropic import Anthropic\n\nsdk = Anthropic(\n    base_url="' +
        location.origin +
        '",\n    api_key="' +
        apiKey(selected) +
        '",\n    max_retries=0,\n)\nwith sdk.messages.stream(\n    model="' +
        model +
        '", max_tokens=64,\n    messages=[{"role":"user","content":"Hello"}],\n) as stream:\n    for text in stream.text_stream:\n        print(text, end="", flush=True)';
    $("example").onclick = () => copy($("code").textContent);
};
$("address").innerHTML = location.origin + icon("copy");
$("address").onclick = () => copy(location.origin);
$("copy").onclick = () => copy(apiKey(selected));
$("copy-video").onclick = () => copy($("video-base").textContent);
$("theme").onclick = () => theme(!document.documentElement.classList.contains("dark"));
theme(matchMedia("(prefers-color-scheme:dark)").matches);
document.addEventListener("visibilitychange", () => {
    if (document.hidden) polling?.abort();
    else refresh();
});
refresh();
setInterval(refresh, 2000);
