# XA Mass v5.8.0 · Model library, shared multi-protocol channels and Playground agent

The forward-upgrade baseline is v5.7.0. Use the verified Runtime ZIP and
follow its DEPLOY.md. Run the deployment dry run before maintenance. Keep
the PostgreSQL 17 binding, Redis scope, original Host and provider identities,
secrets and recovery point. Drain the Usage Writer before switching.

## Model library and unified access (V22–V23)

- **V22 (minimum Runtime contract 15):** Adds nullable `llm.actual_models.profile`
  and `llm.settings.profile_revision` for unified model-library metadata without
  advancing Key authorization revisions. Existing registrations, aliases,
  channels and prices require no operator input. After switching, check
  `GET /api/v1/llm/supply/definitions/model-library` as an administrator.
- **V23 (minimum Runtime contract 16):** Retires the `coding_only` client-type
  restriction so authorized Keys can reach granted chat models from ordinary
  Messages clients and Playground alike. Review existing chat model grants on
  the previous deployment before switching and withdraw any incompatible grant.

## Native Responses and shared multi-protocol channels (V24–V25)

- **V24 (minimum Runtime contract 17):** Extends channel protocols to include
  `openai_responses` alongside `anthropic_messages` and `seedance`, enabling
  native Responses API and official Codex clients while retaining existing
  channel IDs, mappings, approvals, personal Keys and billing records.
- **V25 (minimum Runtime contract 18):** Separates protocol definitions and
  model mappings into `llm.api_provider_protocols`, `llm.protocol_model_mappings`
  and `llm.builtin_channel_protocols`, and keys `llm.instance_models` by
  protocol so one channel can serve multiple protocols and share Worker
  capacity. Existing single-protocol channels, approvals, instance credentials,
  registration identities, video tasks, Usage and wallets remain intact without
  channel merging.
- **Text Pool dimensions and legacy Hosts:** The standard installer appends the
  two optional protocol collection dimensions (`messagesModel`, `responsesModel`)
  to `chat-model-target` while keeping the total within six. Compatible legacy
  v5.7.0 external LLM Hosts can remain online for existing single-protocol
  supply; upgrade independent Host JARs before adding a second protocol to a
  remote channel.
- **Consumer workbench and Playground:** Delivers the redesigned consumer
  workbench (multi-group identity selection, fixed Key ownership, admin
  self-use grants) and browser Agent Harness Playground for text and video
  flows. The installer still verifies public Messages in JSON and SSE modes; no
  extra paid Responses or video call is issued during upgrade acceptance.

## Recovery

Earlier binaries cannot serve the upgraded V25 (contract 18) database. Resume
an interrupted deployment with the same verified package and original recovery
point. After new activity, prefer forward repair. If a restore is necessary,
recover wallet balances, reservations, Keys, tasks, model library and
application receipts together from one consistent PostgreSQL recovery point
while preserving Redis Runtime data.
