# Seedance Native video

## Connect an existing Ark client

The pilot must be enabled for the signed-in user. In **模型广场 → 视频** select the
actual model and **视频接入指南**. In **个人 API Key** choose a channel authorized
for that model's maker. Keep the SDK and request format. Replace the base URL
with the one shown on this deployment and set the credential to a personal
`xllm_` secret. A platform login credential and a supplier credential are not
accepted for generation.

```python
import os
import time
from volcenginesdkarkruntime import Ark

client = Ark(
    base_url="https://gateway.example.com/api/v1/llm/ark/v3",
    api_key=os.environ["XA_LLM_API_KEY"],
    max_retries=0,
)
tasks = client.content_generation.tasks
ticket = tasks.create(
    model="doubao-seedance-2-0-fast-260128",
    content=[{"type": "text", "text": "A blue paper boat drifts across a quiet lake."}],
    resolution="480p", ratio="16:9", duration=4, generate_audio=False, watermark=False,
)
print(ticket.id)
while True:
    time.sleep(10)
    video = tasks.get(task_id=ticket.id)
    if video.status == "succeeded":
        if not video.content or not video.content.video_url:
            raise RuntimeError("Check this task again for a temporary media link")
        # Download video.content.video_url without credentials.
        break
    if video.status in {"cancelled", "expired", "failed"}:
        raise RuntimeError(video.error)
```

The verified Python consumer uses `volcengine-ark-runtime==5.0.65`.
The SDK's normal retry settings are compatible with the API. Setting
`max_retries=0` also protects against the SDK repeating a billable creation
when it never receives an HTTP response. No request-body deduplication is
performed. Two independent creates with identical input are two tasks.

| Operation below the base URL | Behavior |
| --- | --- |
| `POST /contents/generations/tasks` | Returns `{"id":"cgt-…"}` only after a verified upstream ID and original instance binding are committed. |
| `GET /contents/generations/tasks/{id}` | Reads confirmed status. A successful result may include `content.video_url`, `last_frame_url` and usage. |
| `GET /contents/generations/tasks` | Last seven days, newest first. `page_num` starts at 1, `page_size` defaults to 10 and may be at most 500. Repeat `filter.task_ids`. Also supports `filter.status`, `filter.model` and `filter.service_tier`. Use detail to refresh a missing link. |
| `DELETE /contents/generations/tasks/{id}` | On Beijing Ark, cancellation of a queued task requires a fresh queued status and verified cancellation. A cancelled task remains queryable. Krill requires a terminal task. CheAPI rejects cancellation and deletion. A confirmed terminal deletion on native supply hides the record and preserves its usage. |

Use the [Ark creation API](https://docs.volcengine.com/docs/ark/create-video-generation-task-api?lang=zh)
for model-specific options on **Seedance Native** channels. Text, first and last frame images, multiple references,
video and audio URLs, output size, timing, audio, seed, watermark and return-frame
parameters are passed through. A local alias is resolved once before the
instance replaces the top-level model with its approved upstream mapping.
The gateway never fetches or rehosts input or output media. Use accessible
HTTPS references or small matching `data:image/…;base64,…`, video or audio
data URLs within the complete request limit. The default is 4 MiB and the
maximum is 8 MiB for the full UTF-8 JSON body, including Base64 and field
names. A longer model name after alias resolution must also fit. HTTP 413
means the request needs a smaller body or accessible HTTPS media.
Draft references, `asset://`,
callbacks and undeclared extension fields fail closed. Native aliases do not
add new grants. Video models are excluded from Messages discovery, Desktop
mappings, coding recommendations and the chat Playground.

## CheAPI native supply

Use **模型服务 → 自定义服务 → 视频 · Seedance Native**. For the
[CheAPI main site](https://cheapi.cc/docs/seedance) enter
`https://cheapi.cc/doubao/api/v3`. The editor also completes the bare
`https://cheapi.cc` origin. Confirm the exact destination
`https://cheapi.cc/doubao/api/v3/contents/generations/tasks` before adding
the main site's Bearer credential to a built-in account. Credentials for
another site may fail here. Never give this credential to the customer.

The `/doubao/api/v3` mount accepts the SDK's native creation body and returns
a task ID. Verification checks the mapped upstream ID in the same origin's
`GET /v1/models`. It costs no generation and establishes model visibility
only. The Fast example above uses four seconds at 480p with audio off.
Other models and inputs depend on the provider's actual grants and support.
The Ark SDK sends some unset creation fields as JSON null, including
`callback_url`. The relay path omits these top-level entries. Explicit
`false` and zero values survive, and the final encoded input still has to
fit the request budget. The standard Ark path keeps its original body.

Use `first_frame` and optionally `last_frame` with `image_url` inputs for
frame guidance. For reference generation, supply `reference_image`,
`reference_video` and `reference_audio` in a separate request from frame
guidance. The guide includes examples. With `return_last_frame=True`,
read `video.content.last_frame_url` on success if the supplier returned it.
Check the actual media type before saving a frame. A JPEG can be returned.

### Seedance 2.5 previews

The channel's `videoDraftModels` lists only granted local model IDs mapped
to `doubao-seedance-2-5-260628` on this mount. Select the corresponding Key
in the video guide and enable **示例使用 480p 样片**, or add `draft=True`
and `resolution="480p"` to the Python creation example. The checkbox only
changes the example. Sending that request is a separate billable generation
at the supplier. A normal generation remains the default.

A supported preview has its own task ID. Read it using the original Key.
The returned `draft` flag and the history label reflect the supplier's
receipt. Unsupported models, other channels and missing or incorrect
resolutions fail before dispatch. Turning a preview into another billable
generation with `draft_task` is outside the pilot. No supplier-side task ID
or library asset ID is accepted as a reference.

XA LLM serves the customer's list from owned task records. It only sends
individual status requests to this upstream. Unsupported cancellation and
deletion return HTTP 409 locally. The guide uses `videoDeleteSupported`
for the selected Key's channel. A submission with an unknown outcome must
be reconciled on the original account before considering another order.

## Enable a pilot

Use the [packaged topology](../../distribution/server/src/main/dist/examples/xa-llm/README.md#video-pilot)
and a managed built-in account. The default allow-list is empty. An enabled
feature requires a qualified pool with model, global provider, host and
instance dimensions. Keep the original encryption master key and deployment
binding. Remote video Hosts are outside this pilot.

1. Create a video model with its maker and stable ID, or register it during
   service creation. Select **模型服务 → 自定义服务 → 视频 · Seedance Native**.
   Use the approved fixed HTTPS base URL and Bearer authentication. Examples
   are `https://ark.cn-beijing.volces.com/api/v3` for Beijing Ark and
   `https://api.kbsfdxc.net/api/v3` for Krill. Confirm the final task endpoint.
   Never enter credentials as URL parameters. Protocol, trust target and model
   kind cannot be switched in place. See [CheAPI native supply](#cheapi-native-supply)
   for the main site's prefixed endpoint.
2. Add a separate built-in account. Verification reads one page of tasks
   for the standard Ark path or the model catalog for CheAPI. It never
   generates a video. Enable the account after checking the result.
3. Grant the model and channel to a test group. Each member must be on the
   deployment pilot list, authorized for `chat` with `chat.use`, and have an
   enabled unexpired personal Key choosing the right channel. One Key selects
   one channel per maker. Use separate Keys if the same maker needs different
   chat and video channels.
4. Use **使用情况 → 视频任务** for the member's own history across Keys. A new
   secret for the same Key keeps the original tasks. Another Key, even for
   the same person, cannot list, download or delete them through the native API.
   A paused, expired or revoked Key loses native access. Revocation does not
   stop reconciliation of accepted work. The operator view requires
   `projects.manage` on `chat` and returns safe evidence without customer media.
   The media endpoint independently checks the signed-in owner.
5. Use **接单与并发 → 停止接收新视频任务** to drain a supplier while preserving
   lookup. Disable a compromised account to stop new access, including
   lookups. During disablement the operator sees outstanding work as awaiting
   confirmation. Confirmed history keeps its original states. Instance details
   count ignored response rows (unrequested, ambiguous or invalid) for the
   current Runtime without disclosing their identifiers, text or links.
   Unfinished or uncertain submissions prevent retirement. Video
   credentials cannot be replaced in place because changing the upstream
   account could invalidate all its task IDs. Add a replacement instance.
   Retiring an account prevents link renewal even for an older successful result.

The supplier pays its actual upstream charges. This pilot records provider-reported
completion and total tokens separately, with unknown usage left unknown. No chat
Usage, personal point spending or wallet debit is generated. Key and user concurrent
submission limits still apply. `max-pending` is the separate Runtime-wide ceiling
for unconfirmed or active videos. It does not reserve a dollar budget.

## Execution and recovery

The application owns durable facts in `llm.video_tasks`. One video can have many
physical RPC items over multiple service Task rotations. Create persists an intent
before dispatch. The Runtime sends the approved private request once via
`extension.worker.chat.turn` to a verified built-in route in `chat-workers`.
The same WorkerGroup also serves chat. Qualification includes the global channel
and actual model. Lookup and delete also require the exact original Host and
instance at matching and again immediately before delivery. No caller chooses a
Worker or credentials. Each HTTP operation releases its Worker after the normal
stream receipt. The video itself runs asynchronously at the provider.

One fixed-delay lookup runs per enabled Runtime. It restores only unfinished
records at startup, has no idle database scan and groups work by account and
model. At most four accounts poll concurrently. Standard Ark batches use up to 20 task IDs.
The CheAPI route supports exact reads only. Each round visits at most
20 IDs per account, one request per ID, resuming after the last attempted
ID. Rate limiting defers that account. Large queues can span several rounds.
The service accepts only matching, unambiguous IDs and can read a missing ID
individually. Status polling by a client reads PostgreSQL. A bounded in-memory
cache holds up to 1,024 temporary link sets for up to two minutes. On a cache
miss, a detail read can fetch the exact successful task again under its account
lock. No prompt, media body, signed link, upstream raw reply or secret belongs
in the task table, Redis item, logs or CI evidence. A later running result
cannot replace a confirmed terminal result.

| Symptom | Action |
| --- | --- |
| 403 or 404 | Check pilot membership, Project, Key lifecycle and originating Key. A deleted or foreign task returns the same 404 as an unknown ID. |
| 413 or 429 | Check total encoded input size, group and Key concurrency, unfinished count or rate-limit response. Status reads do not consume a creation slot. |
| `video_not_dispatched` | Check enabled accounts, matching dimensions, delivery and refill coverage. No private delivery was confirmed. |
| `video_submission_unknown`, interrupted POST or missing response | Save `X-XA-Video-Id` if present. Inspect the owner history and original account before deciding whether to make a new request. Do not automatically repeat the POST. |
| `video_lookup_missing` or no progress | Check the original instance and account. The last confirmed state remains visible, with a missing-task diagnostic after repeated misses. Never switch accounts to recover. |
| `video_delete_unsupported` | CheAPI cannot cancel or delete. Query the original ID to track the job. |
| `video_media_unavailable` or missing media | Try a detail read after the link expires. An expired or deleted vendor file cannot be restored by XA LLM. |
| `video_state_changed` or an unconfirmed cancellation | Read the state again. Repeating DELETE after cancellation could delete the terminal record. |

The regular [supply policy](../README.md#shared-model-capacity) still governs
stock. Use a measured shared count that covers the local fleet and a channel
target for rare supply. Coverage is not a reservation. See the
[mixed-load evidence](../acceptance/README.md#seedance-video) before choosing
the pilot concurrency and stock size.
