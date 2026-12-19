import type { GuideModel } from "../consumption/access";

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
    "export CLAUDE_CODE_ENABLE_GATEWAY_MODEL_DISCOVERY=1",
    ...(model ? ["export ANTHROPIC_MODEL=" + JSON.stringify(model)] : []),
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
