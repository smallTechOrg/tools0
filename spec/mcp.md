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
  slug) to be the token's tenant, and requires `viewer`+ for every tool and `editor`+ for the tools that change
  something outside tools0: `linear_create_issue`, `trello_create_card`, `drive_create_file`, `drive_copy_file`,
  `drive_move_file`, `gmail_save_attachment_to_drive`, `comment_google_doc`, `linear_update_issue`, `linear_comment`,
  `trello_update_card` and `trello_comment`. A refusal is an `isError: true` result with a plain reason. A call without the header is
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
| `linear_list_teams` | none | `teams` [`id`, `key`, `name`] |
| `linear_create_issue` | `team` (id, key or name), `title`, `description` (markdown), `priority` (urgent/high/medium/low) | `created`, `identifier`, `url`, `team`, `title` |
| `trello_list_boards` | none | `boards` [`id`, `name`, `lists` [`id`, `name`]] (at most 30 boards) |
| `trello_create_card` | `board` (id or name), `list` (id or name on that board), `title`, `description` | `created`, `url`, `board`, `list`, `title` |
| `drive_create_file` | `kind` (doc/sheet/slides/folder), `name`, `folder_id`, `text` (doc only), `text_format` (plain/markdown, default plain) | `file_id`, `name`, `mime_type`, `web_view_link`, `parent_ids`, `index` |
| `drive_copy_file` | `file_id`, `name` (new name), `folder_id` (target folder) | same as `drive_create_file`, for the copy |
| `drive_move_file` | `file_id`, `folder_id` (new folder) | same as `drive_create_file`, for the moved file |
| `gmail_list_attachments` | `message_id` or `query` (a Gmail search; `has:attachment` is added), at least one | `messages` [`message_id`, `subject`, `from`, `date`, `attachments` [`attachment_id`, `filename`, `mime_type`, `size_bytes`]] (up to 10 messages) |
| `gmail_save_attachment_to_drive` | `message_id`, `attachment_id` or `filename`, `folder_id`, `name` (optional), `convert` (boolean, default false) | same as `drive_create_file`, for the saved file |
| `open_google_file` | `url` (Docs / Sheets / Slides / Drive file link, or the file id), `max_chars` (100–200000, default 40000) | `title`, `url`, `mime_type`, `kind` (doc, sheet, slides, pdf, other), `modified_time`, `owner_email`, `text` (a sheet: each tab as `Tab: <name>`, then its rows, tab-separated), `truncated` |
| `drive_list_folder` | `folder` (folder link or id; `root` is the person's My Drive), `limit` (1–50, default 20), `name_contains` | `folder`, `url`, `items` [`id`, `name`, `url`, `mime_type`, `modified_time`, `owner_email`] (direct children, folders first, then by name), `total`, `truncated` |
| `comment_google_doc` | `url`, `text` (≤ 2000), `quote` (optional: the text in the file it is about) | `url` (link to the comment), `comment_id`, `title` |
| `linear_get_issue` | `issue` (identifier like `ENG-12`, or its Linear link) | `identifier`, `title`, `url`, `state`, `state_type` (backlog, unstarted, started, completed, canceled, triage), `assignee_email`, `updated_at`, `due_date` |
| `linear_update_issue` | `issue`, and any of `state` (name), `assignee_email`, `priority` (0 none, 1 urgent … 4 low), `labels_add` [names], `due_date` (YYYY-MM-DD) | `identifier`, `url`, `title`, `state` |
| `linear_comment` | `issue`, `body` (markdown, ≤ 16000) | `identifier`, `url` (the comment's link) |
| `trello_get_card` | `card` (card link `https://trello.com/c/…` or id) | `title`, `url`, `list`, `closed`, `due`, `due_complete`, `member_emails` (only emails Trello shows), `members` (names), `last_activity` |
| `trello_update_card` | `card`, and any of `list` (name or id on the card's board), `members_add` [emails], `due` (ISO date or date-time), `labels_add` [names] | `title`, `url` |
| `trello_comment` | `card`, `text` (≤ 16000) | `title`, `url` |

Required arguments: `ask_docs` `question`; `search_docs` `query`; `read_document` `document_id`; `record_feedback`
all three; `submit_correction` all but `author_name`; `linear_create_issue` `team`, `title`; `trello_create_card`
`board`, `list`, `title`; `drive_create_file` `kind`, `name`; `drive_copy_file` `file_id`; `drive_move_file`
`file_id`, `folder_id`; `open_google_file` `url`; `drive_list_folder` `folder`; `comment_google_doc` `url`, `text`;
`linear_get_issue`, `linear_update_issue` `issue`; `linear_comment` `issue`, `body`; `trello_get_card`,
`trello_update_card` `card`; `trello_comment` `card`, `text`. The SMA-191 tools (the nine above from `open_google_file`
on) also declare the optional `asker_slack_id` Zer0 injects, and refuse any argument they do not declare
("… does not take status. It takes: …"), per the agent standard.

Annotations: the read tools (`ask_docs`, `search_docs`, `read_document`, `linear_list_teams`,
`trello_list_boards`, `gmail_list_attachments`, `open_google_file`, `drive_list_folder`, `linear_get_issue`,
`trello_get_card`) have `readOnlyHint: true`. Every other tool has `readOnlyHint: false`,
`destructiveHint: false`, `idempotentHint: false`.

- `ask_docs` runs tools0's full agent (search, read, verified quotes, approved corrections) and is logged as
  an interaction in a tools0 conversation keyed by (`channel_id`, `thread_ts`), so earlier turns of the same
  thread are history, the Costs page counts it, and feedback and corrections link to it. With no
  `conversation` it uses one conversation per token. Refusals come back as `kind: ERROR` with a plain
  reason: monthly budget reached, no model configured, no sources yet, tenant suspended.
- Corrections go to the review queue on the Corrections page; only approved ones change future answers
  (unchanged rule).
- Tool errors (bad arguments, unknown document) are `isError: true` results, not JSON-RPC errors.
- The Linear and Drive tools act with the tenant's connected credentials. A tool whose source is not
  connected answers `isError: true` with "<Tool> is not connected in tools0. An admin can connect it on tools0's
  Sources page." The create, copy and move tools run as soon as they are called: Zer0 asks the person to confirm
  first.
- **Trello is borrowed from Zer0** (SMA-219), like GitHub. tools0 stores no Trello key or token. Each Trello tool
  trades the caller's `X-Zer0-Identity` at Zer0's token endpoint (RFC 8693, `subject_token_type`
  `urn:ietf:params:oauth:token-type:jwt`, `requested_token_type` `urn:ietf:params:oauth:token-type:access_token`,
  `audience=trello`) for Trello's API key (`trello_key`) and a token (`access_token`, `trello_account`,
  `expires_in`): scope `trello:read` for `trello_list_boards` and `trello_get_card`, `trello:write` for
  `trello_create_card`, `trello_update_card` and `trello_comment`. Zer0's refusal (`error_description`) is the tool
  error word for word. A loan is kept in memory per person and scope until 30 seconds before it expires, never in
  the database or a log. Trello answering 401 drops the loan and the tool error is "Trello refused Zer0's
  connection. Ask a Zer0 admin to reconnect Trello in Zer0." The background sync and the Sources page borrow with
  `subject_token_type` `urn:zer0:params:oauth:token-type:tenant` and the Zer0 tenant slug as `subject_token`
  (`trello:read` only); the Zer0 slug is the tools0 slug, or the `TOOLS0_ZER0_TENANT_MAP` entry that maps to it.
  In Zer0: connect Trello at `/admin/t/<tenant>/connections` and enable the agent link tools0 → trello with
  `trello:read` and `trello:write`. tools0 has no Trello role rule of its own: Zer0 decides who may borrow
  `trello:write` (its editor role), so the Trello write tools need only `viewer` at tools0. The key and token an
  earlier tools0 stored are deleted by migration V13.
- **Drive writes** (C13). Ids, not names: `file_id` and `folder_id` are Drive ids (letters, digits, `-`, `_`;
  at most 200 characters; `folder_id` may be `root`, the top of My Drive). Limits: `name` 250 characters, `text`
  200,000 characters. `kind` and `text_format` are trimmed and case-insensitive.
  `drive_create_file` without `folder_id` creates at the top of My Drive; `drive_copy_file` without `folder_id`
  copies into the original's folder and without `name` lets Drive name it "Copy of …". `drive_copy_file`'s
  description says it copies, clones or duplicates a file. `index` says what happened to the index:
  `sync_started`, `sync_requested`, `sync_already_running`, `sync_failed` (the write still succeeded) or
  `not_indexed` (no Drive folder is chosen). On HTTP transport without a sync job, the write waits for the sync
  to finish and then reports `sync_started`. A read-only Drive grant answers "Google Drive is connected read-only.
  An admin must reconnect Google on the Sources page to enable Drive writes."

- **Acting as the person** (C14). The three Drive write tools run as the caller's email from the verified Zer0
  identity when the tenant has set up Workspace delegation and the email is on its verified domain; otherwise as the
  connected Google account. Results are the same either way.

- **Gmail attachments** (C15). Both tools read only the caller's own mailbox (their verified Zer0 email); there is no
  mailbox argument. `gmail_list_attachments` is read-only (`readOnlyHint: true`, viewer role).
  `gmail_save_attachment_to_drive` needs the editor role and, like the Drive write tools, runs as soon as called.
  Attachments over 25 MB are refused. `convert: true` turns Word, Excel, PowerPoint, OpenDocument, RTF, text and CSV
  files into a Google Doc, Sheet or Slides (the result's `mime_type` says which); a file of another kind is refused.

- **Google files by link, as the person** (SMA-191). `open_google_file`, `drive_list_folder` and
  `comment_google_doc` call Google only as the caller's verified Zer0 email through Workspace domain-wide delegation
  (scope `drive`, already in the grant); with no delegation for that person they refuse with `no_access` and never
  fall back to the connected account, so a person reaches only what their own Google account can. They open the link
  directly, not tools0's index. Text: a Doc or Slides file is Drive's plain-text export, a Sheet Drive's workbook
  export (every tab), a PDF, Office, text or HTML file its download; anything else (images, folders, …) is
  `unsupported`; over 20 MB (or Drive's own export limit) `too_large`. Errors carry a code in
  `structuredContent.error` (`no_access`, `not_found`, `unsupported`, `too_large`) next to a plain `message`.
  `drive_list_folder` lists only direct children; `total` counts every match up to 10,000. The comment link is the
  file's link with `disco=<comment_id>`. A comment with `quote` shows the quoted text; Drive does not anchor
  API comments to a place in a Google Doc.
- **Existing Linear issues and Trello cards** (SMA-191). The get tools are read-only; the Linear update and comment tools
  need editor, and Zer0 decides the Trello ones when it lends `trello:write`. They use the tenant's connected Linear key and the Trello key and token Zer0 lends (see above), so
  changes show as made by that account.
  An update resolves every name (state, assignee, label, list, member) before writing anything: a name that matches
  nothing changes nothing and the error lists what exists. Updates only add labels and members (never remove) and
  never change a title or description. A missing issue or card is `isError` with `structuredContent.error`
  `not_found`. A Trello due date given as a day is that day at 12:00 UTC.

## Not offered over MCP

- Editing the content of an existing file, issue or card (a title, description or file text); renaming; deleting,
  archiving or trashing anything; removing labels or members; changing sharing or permissions. A Drive move only
  changes a file's folder; a Linear or Trello update only changes state, list, assignee, members, priority, labels
  (added) and due date; a comment only adds a comment.
- Uploading arbitrary files to Drive, except saving an attachment of the caller's own Gmail (C15), up to 25 MB.
  Otherwise only new Google Docs, Sheets, Slides and folders, and copies.
- Streaming progress (Zer0 shows its own status).

tools0's own Slack bot keeps its confirm-gated Linear drafts (C7) and has no Drive write tools
(spec/agent.md). It no longer drafts Trello cards (SMA-219): a Trello write needs the person's Zer0 identity, which a
Slack click does not carry, so it tells the person to ask Zer0, and a Trello draft left from before fails with "Trello
cards are now created through Zer0, which knows who is asking. Ask Zer0 to add the card."

## SMA-234: "me", Linear projects, reading GitHub

- **"me".** `linear_list_issues` (`assignee`), `linear_create_issue` (`assignee`) and `linear_update_issue`
  (`assignee_email`) accept `"me"`, `"myself"` or `"I"`. tools0 replaces it with the email of the verified
  X-Zer0-Identity. With no identity email, the call is refused with a plain reason. Anything else must be an email.
- **Linear.**
  - `linear_list_projects` (optional `team`): read-only.
  - `linear_list_issues` (`assignee`, `team`, `project`, `state` open|closed|all with open as the default,
    `updated_since` YYYY-MM-DD, `limit` ≤ 100): read-only, most recently updated first, and `truncated` when there
    are more.
  - `linear_create_issue` takes `project` (name or id, matched within the team) and `assignee`.
  - `linear_update_issue` takes `project` to move an issue.
- **GitHub (all read-only, `github:read`).**
  - `github_pr_files`: changed files with patches, an optional `path` filter, and diff budgets of 40,000 characters
    in total and 8,000 per file. Cut patches are marked `patch_truncated`.
  - `github_pr_commits`: up to 100 commits.
  - `github_comments`: conversation comments, plus inline review comments for a PR (the last 60 of each).
  - `github_read`: a file, or a folder listing, at a ref. Paths containing `..` are refused.
  - `github_compare`: `base...head`, with branch slashes kept raw.
