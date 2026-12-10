# tools0 as an MCP server (for Zer0)

tools0 is becoming the documentation agent behind **Zer0**, the master agent that owns Slack and talks to
every agent in the stack. Zer0 reaches tools0 over the **Model Context Protocol** (MCP).

## Transport

- `POST /mcp`: Streamable HTTP, stateless, JSON responses only (no SSE stream, no session id). JSON-RPC 2.0
  methods: `initialize`, `notifications/initialized` (202, no body), `ping`, `tools/list`, `tools/call`.
  Batches are not supported. `GET /mcp` answers 405.
- Protocol version: tools0 echoes the client's `protocolVersion` when it is one it knows
  (`2025-06-18`, `2025-03-26`), otherwise answers `2025-06-18`.
- **Auth:** `Authorization: Bearer d0-mcp-…`. Each token belongs to one tenant, is created on the
  **Agents** admin page, is shown once, and is stored only as a SHA-256 hash. Missing or unknown token: HTTP
  401 with a JSON-RPC error. A revoked token stops working immediately. Every tool call is scoped to the token's
  tenant; nothing in the arguments can name another tenant. Besides these, `TOOLS0_MCP_TOKEN` (the one MCP setting
  every smallTech agent has, zer0 `spec/agent-standard.md` section 3) is accepted, compared in constant time, and acts
  for the configured tenant (`TOOLS0_TENANT_SLUG`, default `smalltech`). In production it comes from Secret Manager
  secret `tools0-mcp-token`, the same value as Zer0's `zer0-mcp-token-tools0`.
- **Who is asking (Zer0 identity):** Zer0 adds `X-Zer0-Identity: <JWT>` (contract v1, section A) next to the bearer
  token. On `tools/call` tools0 verifies it (RS256 from Zer0's JWKS, `iss`, `aud` = `tools0`, `exp`/`iat` with 60 s
  skew, `typ` = `zer0-identity`), requires the claim `tenant` (mapped with `TOOLS0_ZER0_TENANT_MAP`, else the same
  slug) to be the token's tenant, and requires `viewer`+ for every tool and `editor`+ for `linear_create_issue` and
  `trello_create_card`. A refusal is an `isError: true` result with a plain reason. A call without the header is
  always refused. `initialize`, `ping` and `tools/list` are not filtered. Identity
  decides who may use tools0; the `audience` below still alone decides which documents. Details:
  [zer0-identity.md](zer0-identity.md).

## Access control stays in code, not in the model

The caller (Zer0's code, not its model) says who will see the answer:

```json
"audience": { "members": [ { "slack_user_id": "U1", "email": "a@x.com" } ] }
```

An empty or missing audience means **shared knowledge only**, exactly as for a public Slack channel. tools0
trusts the audience the token holder sends; that is why tokens are per tenant and revocable. Zer0 must build
the audience the way tools0 built it for Slack (DM: the asker; private channel: every human member; public or
unknown channel: nobody).

## Tools

| Tool | Arguments | Result (`structuredContent`, also as JSON text) |
|---|---|---|
| `ask_docs` | `question`, `audience`, `conversation` (`channel_id`, `thread_ts`, `is_dm`, `channel_private`), `asker_slack_id` | `interaction_id`, `kind` (ANSWER/CLARIFY/UNKNOWN/ERROR), `answer` (Slack mrkdwn), `confidence`, `citations` [`index`, `title`, `url`, `quote`], `follow_ups`, `suggested_people`, `used_restricted`, `cost_usd` |
| `search_docs` | `query`, `audience`, `limit` (1–50, default 20) | `hits` [`document_id`, `title`, `source`, `url`, `owner`, `modified_at`, `snippet`], `total` (all matches), `truncated` (more matched than returned), `broadened` |
| `read_document` | `document_id`, `audience`, `max_chars` (default 20000) | `document_id`, `title`, `source`, `url`, `text`, `truncated` |
| `record_feedback` | `interaction_id`, `slack_user_id`, `rating` (up/down) | `ok` |
| `submit_correction` | `interaction_id`, `author_slack_id`, `author_name`, `correction` | `correction_id`, `status: pending` |

- `ask_docs` runs tools0's full agent (search, read, verified quotes, approved corrections) and is logged as
  an interaction in a tools0 conversation keyed by (`channel_id`, `thread_ts`), so earlier turns of the same
  thread are history, the Costs page counts it, and feedback and corrections link to it. With no
  `conversation` it uses one conversation per token. Refusals come back as `kind: ERROR` with a plain
  reason: monthly budget reached, no model configured, no sources yet, tenant suspended.
- Corrections go to the review queue on the Corrections page; only approved ones change future answers
  (unchanged rule).
- Tool errors (bad arguments, unknown document) are `isError: true` results, not JSON-RPC errors.

## Not in this phase

Drafting Linear issues and Trello cards stays in tools0's own Slack bot until Zer0 takes it over; tools0 keeps
indexing Linear and Trello as knowledge. No streaming progress over MCP (Zer0 shows its own status).
