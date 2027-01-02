import type { GuideModel } from "../consumption/access";

// The CLI acceptance runs the same provider configuration shown in the workbench.
export function codexConfig(base: string, model: string) {
  if (!model) throw new Error("请选择实际模型");
  return [
    "model = " + JSON.stringify(model),
    'model_provider = "xa-llm"',
    'web_search = "disabled"',
    "",
    "[shell_environment_policy]",
    'exclude = ["XA_LLM_API_KEY"]',
    "",
    "[model_providers.xa-llm]",
    'name = "XA LLM"',
    "base_url = " + JSON.stringify(base + "/v1"),
    'env_key = "XA_LLM_API_KEY"',
    'wire_api = "responses"',
    "supports_websockets = false",
    "request_max_retries = 0",
    "stream_max_retries = 0",
    "",
    "[model_providers.xa-llm.capabilities]",
    'remote_compaction = "unsupported"'
  ].join("\n");
}

export function responsesExample(base: string, id: string) {
  const quote = (s: string) => "'" + s.replaceAll("'", "'\\''") + "'";
  const body = {
    model: id,
    input: "你好",
    stream: true,
    store: false,
    max_output_tokens: 128
  };
  return [
    "curl -sS -N " + quote(base + "/v1/responses"),
    '-H "Authorization: Bearer $XA_LLM_API_KEY"',
    '-H "Content-Type: application/json"',
    '-H "Accept: text/event-stream"',
    "-d " + quote(JSON.stringify(body))
  ].join(" \\\n  ");
}

export function piConfig(
  base: string,
  env: string,
  models: GuideModel[],
  fragment = false
) {
  if (!models.length) return "";
  const providers = {
    "xa-llm": {
      baseUrl: base,
      api: "anthropic-messages",
      apiKey: "$" + env,
      authHeader: true,
      models: models.map((m) => ({ id: m.id, name: m.name }))
    }
  };
  return JSON.stringify(fragment ? providers : { providers }, null, 2);
}

export function claudeConfig(base: string, env: string, model?: string) {
  return [
    "export ANTHROPIC_BASE_URL=" + JSON.stringify(base),
    'export ANTHROPIC_AUTH_TOKEN="$' + env + '"',
    model
      ? "export ANTHROPIC_MODEL=" + JSON.stringify(model)
      : "export CLAUDE_CODE_ENABLE_GATEWAY_MODEL_DISCOVERY=1",
    "claude"
  ].join("\n");
}

export function discovery(base: string, env: string, python: boolean) {
  return python
    ? pythonClient(base, env) +
        "\n\nfor model in client.models.list(limit=1000):\n    print(model.id, model.display_name)"
    : 'curl -sS "' +
        base +
        '/v1/models?limit=1000" \\\n  -H "Authorization: Bearer $' +
        env +
        '"';
}

function pythonClient(base: string, env: string) {
  return [
    "import os",
    "from anthropic import Anthropic",
    "",
    "client = Anthropic(",
    "    base_url=" + JSON.stringify(base) + ",",
    '    auth_token=os.environ["' + env + '"],',
    "    max_retries=0,",
    ")"
  ].join("\n");
}

export function messagesExample(
  base: string,
  env: string,
  python: boolean,
  id: string,
  stream: boolean,
  session: boolean
) {
  const body = {
    model: id,
    max_tokens: 128,
    messages: [{ role: "user", content: "你好" }]
  };
  if (!python) {
    return [
      "curl -sS " + (stream ? "-N " : "") + '"' + base + '/v1/messages"',
      '-H "Authorization: Bearer $' + env + '"',
      '-H "Content-Type: application/json"',
      '-H "anthropic-version: 2023-06-01"',
      ...(session ? ['-H "X-XA-Session-Id: $XA_SESSION_ID"'] : []),
      "-d '" + JSON.stringify({ ...body, stream }) + "'"
    ].join(" \\\n  ");
  }
  return [
    pythonClient(base, env),
    "",
    "request = " + JSON.stringify(body, null, 2),
    ...(session
      ? ['request["extra_headers"] = {"X-XA-Session-Id": os.environ["XA_SESSION_ID"]}']
      : []),
    ...(stream
      ? [
          "with client.messages.stream(**request) as stream:",
          "    for text in stream.text_stream:",
          '        print(text, end="", flush=True)'
        ]
      : ["print(client.messages.create(**request).content)"])
  ].join("\n");
}
