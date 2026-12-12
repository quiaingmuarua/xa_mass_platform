# XA LLM Python client

Use Python 3.11 or newer with a Chat-enabled XA Mass Runtime. The operator needs
`chat.use` and a grant for the `chat` Project. No Worker registration or model
Provider credential is needed. The client has no third-party runtime dependencies.

## Install and run

From `xa-llm/`, install the client or build a wheel to copy to another project.

```sh
python -m pip install ./client
python -m pip wheel --no-deps ./client -w build/dist
```

Set `XA_MASS_BASE_URL` to the Runtime origin. Use HTTPS remotely. Local HTTP is
limited to loopback. Supply `XA_MASS_API_KEY` through your environment or secret
manager. In Bash you can enter it without putting the value in shell history.

```sh
export XA_MASS_BASE_URL=http://127.0.0.1:18500
read -rs -p 'XA Mass API key ' XA_MASS_API_KEY
export XA_MASS_API_KEY
xa-llm models
xa-llm infer --model qwen3-0.6b --prompt "你好" --trace
printf '请简短回答' | xa-llm infer --json
xa-llm cancel "$TURN_ID"
```

The catalog lists configured models. A listed model may have no eligible Worker.
Without `--model`, the CLI requests the catalog default. Each command submits one
turn. Use stdin for sensitive prompts. Plain output streams text to stdout and the
turn ID to stderr. Use that ID from a second terminal with the same caller key.
The first Ctrl+C requests Stop and waits briefly for the original stream. A second
Ctrl+C exits immediately. DELETE acknowledgement alone cannot establish cancellation.

`--trace` shows server stages and client timings separately on stderr.
`--json` emits one JSON object per event on stdout, including `type`, `turnId`,
`messageId` and the event fields. Terminal events include `firstDataMillis` and
`elapsedMillis`. Stream output includes model text and should be treated as private.
Missing trace details are unknown. A completed response has passed sequence,
UTF-8 byte, SHA-256 and Worker consistency checks. Independent proof of resource
eligibility and actual inference requires Runtime and Provider observations.

| Exit | Meaning |
| --- | --- |
| 0 | Catalog read, Stop acknowledged or verified completion |
| 2 | Invalid input or configuration |
| 3 | Incomplete turn, including observed cancellation |
| 4 | HTTP rejection |
| 5 | Invalid protocol, receipt or missing terminal |
| 6 | Network failure or timeout |
| 130 | User interrupted the command again |

## Python

```python
from xa_llm import Client

client = Client.from_env()
catalog = client.models()
messages = [
    {"role": "user", "content": "记住蓝色"},
    {"role": "assistant", "content": "好的"},
    {"role": "user", "content": "我刚才说的是什么颜色？"},
]
with client.infer(messages, model=catalog.default_model) as turn:
    for event in turn:
        if event.type == "data":
            print(event.data, end="", flush=True)
    print(turn.result)
```

`Client(base_url, api_key)` accepts explicit configuration. Entering the context
submits the POST exactly once. Each `Event` has a `type` and `payload`. Keep
iterating after `turn.cancel()` or `client.cancel(turn.turn_id)` to observe the
actual outcome. Completion may win the race. Leaving the context closes the reader.
`turn.result` is available on a validated terminal. Its `text` retains the received
prefix even for `outcome == "incomplete"`. Inspect `reason`, `worker_id`, `provider`,
`trace`, `first_data_ms` and `elapsed_ms` for diagnostics. The caller owns history,
up to eight completed pairs followed by one user message, 4 KiB per user message
and 32 KiB total in UTF-8.

Handle `ConfigurationError`, `AdmissionError` (with HTTP `status`), `ProtocolError`
and `TransportError` through their common base `ClientError`. There is no automatic
retry, redirect or model fallback. A network failure can leave submission uncertain.
