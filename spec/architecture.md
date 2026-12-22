# Architecture

## Stack

| Layer | Choice | Rationale |
|---|---|---|
| Language | Java 25 | Binding user requirement (Java). 25 is the JDK installed on the build machine. |
| Framework | Spring Boot 4.1 (Web MVC, JDBC, Scheduling) | Assumed: the mainstream Java service framework; gives config, scheduling, health and a web layer for the dashboard in one process. |
| Build | Maven via the checked-in wrapper `./mvnw` | No global build tool needed; the wrapper pins the version. |
| Database | PostgreSQL 14+ | One store for content, the keyword index, conversations and corrections. Full-text search (`tsvector` + GIN) is the retrieval index. No vector extension. |
| Migrations | Flyway (`src/main/resources/db/migration`) | Schema changes are versioned and verifiable. |
| Data access | Spring `JdbcClient` with hand-written SQL | Full-text queries and tenant scoping are explicit; no ORM. |
| LLM | Anthropic via `com.anthropic:anthropic-java`, model `claude-sonnet-5-5` (env-overridable); or any OpenAI-compatible endpoint set by the deployment (`TOOLS0_LLM_*`, production: router0) or on the Model page | User chose Anthropic and Sonnet 5.5 for cost; the operator moved production to the router0 gateway (same model). |
| Slack | Bolt for Java: Socket Mode for the single-company pilot, HTTP events (own signature-verified controller) for the distributed app | User chose Socket Mode: no public URL while piloting; the distributed app needs HTTPS events. |
| Google Drive | `google-api-services-drive` v3 with the admin's own Google sign-in (OAuth 2.0 authorization-code flow, offline access, scope `https://www.googleapis.com/auth/drive` since SMA-180, was `drive.readonly`) | User decision: no service account; Drive is connected from the dashboard. User decision (SMA-180): the full `drive` scope, because creating, copying and moving files the admin did not create needs it (`drive.file` would only reach files tools0 made). Both are Google "restricted" scopes, so the OAuth app's verification class does not change. Reconnect impact: grants stored before SMA-180 stay `drive.readonly`; reads keep working, Drive writes fail with a reconnect message until an admin connects Google again (C13). The scope a grant holds is not stored: a read-only grant is detected from Google's insufficient-scope 403 on the write call, so no migration is needed. |
| Text extraction | Drive export for Google Docs/Sheets/Slides; Apache PDFBox for PDFs | Whole-document plain text is what the agent reads. |
| Web UI | Server-rendered HTML (Thymeleaf) served by the same app | The dashboard is small; no separate front-end build. |
| Tests | JUnit 5, Spring Boot Test, real local Postgres (`tools0_test`) | Production DB engine in tests; fakes only for Slack, Drive and Anthropic network edges. |

There is deliberately no embedding model and no vector store (user decision).

## Layout

```
pom.xml, mvnw, .mvn/            build
.env.example                    every env var, documented
slack/manifest.yml              Slack app manifest to paste at api.slack.com
spec/                           this spec
NOTES.md                        build journal (harness friction only)
src/main/java/com/tools0/
  Tools0Application.java
  config/                       typed settings (Tools0Properties), .env loading, beans
  tenant/                       Tenant, TenantService (create/find/suspend)
  tenant/local/                 single-tenant compatibility layer: the configured tenant and the pilot Slack app
                                registration (nothing else may use it)
  knowledge/                    Document model, DocumentRepository (upsert, search, read)
  source/                       SourceConnector SPI, SyncService, SyncRun log
  source/drive/                 DriveClient, DriveConnector, text extraction
  source/linear/, source/trello/  LinearClient/TrelloClient (network edge), connection, connector, rendering;
                                TrelloAccess/TrelloSession: Trello's key and token borrowed from Zer0 per call
                                (SMA-219), cached in memory only, dropped on a Trello 401
  source/slack/                 Slack history connector (channel selection, rendering, sync)
  source/gmail/                 GmailClient (network edge), service-account token source, connection, connector,
                                WorkspaceAccess (delegation check, SMA-185)
  source/figma/                 FigmaClient (network edge, REST with X-Figma-Token), connection (token, teams,
                                projects), connector, rendering
  action/                       PendingAction, drafts repository, ActionService (the Slack bot's writes: confirmed
                                Linear issues; Trello cards now go through Zer0, SMA-219)
  mcp/                          MCP tools (McpTokens, DocsTools; the endpoint is web/mcp/McpController). The other places that write outside
                                tools0: ToolActions (Linear issues, Trello cards) and DriveActions (Drive create, copy,
                                move; SMA-180). Nothing else writes to a tool.
  budget/                       BudgetService: hard monthly spend cap
  agent/                        AgentService (tool loop), tools, AnswerVerifier, LlmClient
  conversation/                 Conversation + Interaction log
  slack/                        SlackGateway (Bolt app), event handlers, message rendering, SlackWorkspaces
                                (workspace registry) and SlackMessengers (a Slack client per tenant)
  web/                          /health, status page (landing page in multi-tenant mode)
  web/slack/                    /slack/events and /slack/interactions (signed), Add to Slack install flow
  web/admin/                    admin guard, Sources page (connect Drive, pick folders, sync now), Start page,
                                Zer0 admin sessions (Zer0AdminSessions, the only admin sign-in)
  web/zer0/                     Sign in with Google via Zer0 (Zer0LoginController: /admin/login, /auth/zer0/*,
                                /admin/logout)
  zer0/                         Zer0 identity: settings, discovery/JWKS client, token verification, MCP identity
                                gate (spec/zer0-identity.md)
  crypto/                       TokenCipher (AES-GCM for stored grants)
src/main/resources/
  application.yml
  db/migration/V*.sql
  templates/                    Thymeleaf pages
src/test/java/com/tools0/        mirrors main
```

## Conventions

- **Tenant scoping.** Every table except `tenant` has `tenant_id NOT NULL`. Every
  repository and service method takes a tenant id explicitly; no query runs without it, and there is no
  ambient "current tenant" (see [Tenant resolution](#tenant-resolution-phase-7a)). Every statement carries
  `tenant_id` in its `WHERE`/`JOIN`, and ids that arrive from a user (document, correction, draft, source,
  channel ids) are only ever looked up together with the caller's tenant id, so another tenant's id behaves
  like an id that does not exist. As a backstop, V8 adds composite foreign keys `(child_id, tenant_id) ->
  (parent id, tenant_id)` so the database itself refuses a row that points at another tenant's row.
- **Config.** All settings come from env vars prefixed `TOOLS0_`, bound to
  `Tools0Properties`. A `.env` file at the repo root is loaded at startup if present. Never
  read `.env` in tests or print a secret.
- **Degraded boot.** The app must start with any external credential missing. A missing
  Slack, Drive or Anthropic credential disables that integration and shows on the status
  page; it never crashes startup.
- **Network edges behind interfaces.** `LlmClient`, `DriveClient`, `LinearClient`, `TrelloClient`, `FigmaClient`
  and `SlackMessenger` are interfaces so tests substitute fakes. (`HttpFigmaClient` is tested against a local fake
  Figma HTTP server instead, `tools0.figma.api-url` pointing at it.) Everything else is tested for real.
- **One LLM loop per question.** Never call the model per document, per line or per
  token of output.
- **Run command.** `./mvnw spring-boot:run` from the repo root. Port from
  `TOOLS0_PORT` (default 8080).
- **Gate.** `./mvnw -q verify` runs all tests against `tools0_test`.
- **Logging.** SLF4J. Never log document bodies, tokens or keys; log ids and counts.
- **Time.** `Instant`/`timestamptz` everywhere, UTC.

## Data model (Phase 1)

- `tenant(id, slug, name, slack_team_id, created_at, monthly_budget_usd, status, admin_emails)` — the last
  three are Phase 7a: the tenant's own monthly cap (null: the global default), `ACTIVE|SUSPENDED`, and a
  comma-separated list of admins (no longer read or written: admins are decided in Zer0).
- `source(id, tenant_id, kind, name, config jsonb, visibility, created_at)` — `kind` is
  `GOOGLE_DRIVE` in Phase 1; its `config` holds the chosen folders as
  `{"folders":[{"id":"…","name":"…"}]}`. `visibility` is `SHARED` or `RESTRICTED`.
- `document(id, tenant_id, source_id, external_id, title, mime_type, url, owner_name,
  owner_email, modified_at, body, body_chars, content_hash, search tsvector, deleted,
  synced_at)` — unique on `(tenant_id, source_id, external_id)`. `search` is a generated
  column: title weighted A, body weighted B. GIN index on `search`.
- `source_credential(id, tenant_id, source_id UNIQUE, account_email, encrypted_refresh_token,
  encrypted_secret, created_at)` — the stored secret of a source. Google keeps its refresh token
  in `encrypted_refresh_token`; Linear keeps encrypted JSON in `encrypted_secret`
  (Phase 3); at least one is set. Trello no longer has a row: it is borrowed from Zer0 (SMA-219); a row stored by an
  earlier tools0 is deleted by migration V13 (`V13__delete_trello_credential.sql`, only rows whose source is
  `TRELLO`; the source row and its board selection stay). `account_email` is the display name of the account. Everything
  is AES-256-GCM encrypted with `TOOLS0_ENCRYPTION_KEY`; it is never logged or shown.
- `sync_run(id, tenant_id, source_id, started_at, finished_at, status, added, updated,
  removed, skipped, failed, error)`
- `conversation(id, tenant_id, channel_id, thread_ts, is_dm, created_at)` — unique on
  `(tenant_id, channel_id, thread_ts)`. For a DM, `thread_ts` is the empty string: the
  whole DM is one conversation.
- `interaction(id, tenant_id, conversation_id, slack_user_id, question, answer, kind,
  confidence, citations jsonb, steps, input_tokens, output_tokens, cost_usd, duration_ms,
  error, created_at)`

Phase 2 adds:

- `feedback(id, tenant_id, interaction_id, slack_user_id, rating UP|DOWN, created_at)` —
  unique on `(interaction_id, slack_user_id)`.
- `correction(id, tenant_id, interaction_id, author_slack_id, author_name, question,
  original_answer, correction_text, edited_text, status PENDING|APPROVED|REJECTED, from_dm,
  created_at, reviewed_at, search tsvector)` — `search` covers the question and the edited
  (else extracted) text, GIN indexed.
- `feedback_prompt(id, tenant_id, conversation_id, interaction_id UNIQUE, created_at,
  cleared_at)` — a thread waiting for a correction.
- `interaction.correction_ids jsonb` — approved corrections shown to the model for that answer.

Phase 3 adds:

- `source.kind` values `LINEAR` (config `{"teams":[{id,key,name}]}`) and `TRELLO` (config
  `{"boards":[{id,name}]}`), both `SHARED`. A `TRELLO` source exists without any `source_credential` (SMA-219).
- `pending_action(id, tenant_id, conversation_id, interaction_id nullable, requested_by_slack_id,
  kind LINEAR_ISSUE|TRELLO_CARD, params jsonb, status PENDING|DONE|CANCELLED|EXPIRED|FAILED,
  result_url, error, created_at, resolved_at)` — an issue or card drafted for the asker to
  confirm. `DONE` is set when the confirm click claims the draft, just before the item is
  created; `result_url` is filled when it exists, and a failed create becomes `FAILED`.

Phase 4a adds (migration `V5__access_control.sql`):

- `document.restricted boolean not null default false` — existing documents stay unrestricted.
- `document_principal(tenant_id, document_id, principal text, PRIMARY KEY (document_id, principal))`,
  deleted with its document, index on `(tenant_id, principal)`. A principal is a lowercase string:
  a Slack user id (`u…`) or an email.
- `identity(tenant_id, slack_user_id, email, display_name, is_bot, deleted, updated_at)`, unique on
  `(tenant_id, slack_user_id)` — a cache of Slack users, refreshed when older than 24 hours. `email`
  is null when the app lacks the `users:read.email` scope. (`deleted` marks deactivated users.)
- `source.kind` value `SLACK` (name `Slack history`, config `{"channels":[{"id","name","private"}]}`).

Phase 5 adds (migration `V6__gmail_and_private_answers.sql`):

- `document.version text` (nullable): the source's version of an item, used to skip unchanged items
  (Gmail's thread `historyId`).
- `interaction.used_restricted boolean not null default false`: set when the answer cited a restricted
  document; admin pages also join the cited ids to `document.restricted`.
- `source.kind` value `GMAIL` (name `Gmail`, visibility `SHARED`, every document restricted). Its secret is
  the service account key JSON in `source_credential.encrypted_secret`; `config` is
  `{"mailboxes":[{"email","viewers":[...]}], "adminEmail": "..."}`. Each thread's principals are the mailbox
  email plus its viewers.

Phase 9 (SMA-185) adds no table. `source.config` of the `GMAIL` source also holds `{"domains": ["example.com", ...]}`:
the Workspace domains proved by *Check access*. The Gmail source row may exist without a credential when a tenant uses
tools0's own service account.

Later phases add channel settings.

SMA-115 (Figma) adds no migration:

- `source.kind` value `FIGMA` (name `Figma`, visibility `SHARED`). Its secret is the personal access token as
  encrypted JSON in `source_credential.encrypted_secret`; `config` is `{"teams":[{id,name,allProjects}],
  "projects":[{id,name,teamId}]}`.
- Two documents per file: `file:<key>` (mime `application/vnd.figma.file`) and `comments:<key>`
  (`application/vnd.figma.comments`, only when the file has comments). `document.version` of the file document is
  `<figma version>;comments=<yyyy-mm-dd>`, the day its comments were last read.

## Access model (implemented in Phase 4a)

A document is either **shared** (`restricted = false`, the default: Drive, Linear, Trello, Grain, Figma, public
Slack channels) or **restricted** (`restricted = true`), in which case `document_principal` holds who
may see it: for a private Slack channel, the channel's current members (Slack ids, plus their emails
when known); for Gmail, the mailbox owner's email plus any extra viewers of that mailbox. Writes replace the principal set (`DocumentStore.
upsertRestricted`) and `refreshAccess` brings unchanged documents up to date, so a membership change
lands at the next sync.

When answering, the conversation **audience** is every member of the channel tools0 answers in, or the
one person in a DM. It is built by the Slack layer from `conversations.members`, resolved through the
`identity` cache to `(slackUserId, email?)` pairs; bots, deactivated users and tools0 itself are dropped;
a person Slack cannot describe stays in by id only; if the member list of a channel cannot be read the audience is
empty, so only shared knowledge is used (everyone in the channel sees the answer, so the asker's own
access is not enough). A channel with fewer than two people (not counting bots) is treated as an unknown audience and sees
shared knowledge only, because more people can join it later. DMs and group DMs are never indexed.

**Eligibility rule.** A restricted document is eligible only if the audience has at least one member
and every member is covered, where a member is covered when their lowercase Slack id or lowercase email
is one of the document's principals. An empty audience sees no restricted documents. The rule is one
SQL predicate (`JdbcKnowledgeSearch.ELIGIBLE`) used by `search` (including the any-term retry and the
source-kind filter), `findById` and `recent`; a hidden document leaves no hit, snippet, title or
existence signal, and `findById` of a hidden id is empty exactly like a missing id. `count` stays
tenant-wide. `AgentService`, `KnowledgeTools` and `AnswerVerifier` pass the request's audience to every
call, so the verifier cannot confirm a quote from a document the audience cannot see.

## Tenant resolution (Phase 7a)

One deployment serves many companies. Nothing looks a tenant up globally: the tenant is established once, at
the edge of each kind of work, and passed down as an explicit `tenantId` argument (a plain parameter rather
than a thread-local or request-scoped holder, so code cannot run for a tenant nobody named).

| Work | Where the tenant comes from |
|---|---|
| An admin request (`/admin/**`) | `AdminGuard` accepts only a `Zer0AdminSessions` session (Sign in with Google via Zer0; Zer0 role `admin` for tools0 in the tenant the `tenant` claim maps to). It holds an `AdminPrincipal(tenantId, displayName, email, zer0Subject)`, stored on the request; controllers receive it as a method parameter. There is no password, Slack or loopback sign-in (spec/zer0-identity.md). |
| An MCP call (`/mcp`) | The per-tenant bearer token (`McpTokens`). Every `tools/call` also needs `X-Zer0-Identity`: the person's Zer0 `tenant` must map to that same tenant and their role must allow the tool (`McpIdentityGate`, spec/zer0-identity.md). A Drive write acts on that tenant's own Drive grant only. |
| A Slack event, reaction or button click | The payload's workspace (`team_id`), over Socket Mode or HTTP. `SlackGateway` looks it up in `SlackWorkspaces.byTeamId` and calls the handler with that tenant id; an event from a workspace nobody registered, or that removed tools0, is ignored (only the team id is logged). Handlers never read a tenant from anywhere else. |
| A scheduled job (`SyncScheduler`, startup sync, weekly digest) | Loops over `TenantService.active()`. Each tenant, and within it each configured connector, is tried on its own, so one failure never stops the rest. A suspended tenant is skipped. |
| `/` and `/health` | Pilot: the configured local tenant only (`LocalTenantResolver`), as before. Multi-tenant mode: a public landing page and `{"status":"ok","version":...}`. They never show any tenant's name or counts beyond the pilot's own. |

`StatusContributor.status(tenantId)` and `SourceConnector.configured(tenantId)` take the tenant they report on;
global components (the database, the model) ignore it.

`tenant/local` is the single-tenant compatibility layer: `LocalTenantResolver` (configured `tools0.tenant.*` to a
tenant), `LocalAdminAuthenticator` and `LocalSlackPilot` (the Socket Mode registration below). Only
`SlackGateway` and `StatusController` use it, by design; a test fails if anything else does, or if any code calls
a "current tenant" lookup.

### Slack workspace registry

`slack_installation(id, tenant_id UNIQUE, slack_team_id UNIQUE, team_name, encrypted_bot_token, bot_user_id,
installed_by, scopes, created_at, updated_at)`: one workspace per tenant and one tenant per workspace. The bot
token is AES-256-GCM encrypted with `TOOLS0_ENCRYPTION_KEY`, decrypted only to build a client, and never logged.

- `SlackWorkspaces`: `byTeamId`, `forTenant`, `register`, `botToken`, `markRevoked`. A revoked installation
  (`revoked_at`, V9) is invisible to all of them until the workspace registers again.
- `SlackMessengers.forTenant(tenantId)`: the `SlackMessenger` for that tenant's workspace (a `BoltSlackMessenger`
  on the tenant's own token), cached per tenant and rebuilt when the tenant is registered again. Every class that
  talks to Slack (question, reaction and draft handlers, corrections, identities, proactive answers, stale-document
  pings, the digest, Slack history, the admin pages) gets its messenger through it. There is no client with a
  global token.
- Pilot: at startup `SlackGateway` calls `auth.test` with `TOOLS0_SLACK_BOT_TOKEN` (retrying as before, never
  crashing startup) and registers the result for the configured tenant. From then on the pilot is routed through
  the same registry as any other workspace. This needs `TOOLS0_ENCRYPTION_KEY`.
- In-memory state is keyed by tenant: event de-duplication, per-conversation queues, identity-scope warnings,
  Slack-history name caches and skip notes. Slack ids (channels, threads, users) are only unique within a
  workspace.

### Per-tenant limits and settings

- `BudgetService.monthlyCap(tenantId)`: the tenant's own `monthly_budget_usd` when it is positive, else the
  global `TOOLS0_MONTHLY_BUDGET_USD`. The cap is checked where it always was (questions, repeat-question answers,
  themes, the digest).
- `status = SUSPENDED`: questions are refused politely, draft buttons do nothing, and syncs and scheduled jobs
  skip the tenant.
- `TenantService` creates and finds tenants by id, slug and Slack team id. The first tenant stays `smalltech`,
  created from configuration.



## Self-serve onboarding (Phase 7b)

Multi-tenant mode is on when `tools0.slack.client-id`, `client-secret` and `signing-secret` are all set
(`Tools0Properties.multiTenant()`); everything below is inert otherwise.

**Slack transports.** Socket Mode (pilot) and HTTP deliver the same payloads to the same entry points,
`SlackGateway.appMention`, `message`, `reactionAdded`, `reactionRemoved` and `blockAction`; the mapping to
`IncomingEvent`/`ReactionEvent`/`DraftClick` and the tenant lookup are shared, so the transport is the only
difference. For HTTP, `SlackEventsController` reads the raw body once, verifies `SlackSignature` on the bytes
(constant-time, 5-minute window; bare 401 otherwise), answers `url_verification`, replies 200 immediately and runs
`SlackHttpEvents` on a virtual thread. `SlackHttpEvents` parses the verified JSON with the Slack SDK model classes
(a subtyped `message` is not a question, as in Bolt) and handles `app_uninstalled`/`tokens_revoked`. Retries
(`X-Slack-Retry-Num`) of an event id already seen are dropped; the handlers de-duplicate by event id and by
channel and ts as well. No servlet adapter for Bolt is on the classpath, and none was added.

**OAuth.** `SlackOAuth` (oauth.v2.access, the bot install) is the network edge, faked in tests like `GoogleOAuth`.
State is random, single-use, bound to the browser session
and expires after 10 minutes (`Clock` bean). `SlackInstaller` turns an install into a tenant plus an encrypted
installation, then greets the installer.

**Sessions.** The admin session (from Sign in with Google via Zer0) holds an `AdminPrincipal`; `AdminGuard` checks
a CSRF token per session on every non-read request. `/admin/login` is excluded from the guard
(spec/zer0-identity.md). `MultiTenantConfig` sets the session cookie flags (always) and warns at startup when the
public URL is not https in this mode.

## Drive writes (SMA-180)

Behaviour is C13; tool arguments are in spec/mcp.md; the `DriveClient` method signatures are pinned in
spec/roadmap.md, Phase 8.

- **Path.** `/mcp` `tools/call` -> `McpIdentityGate` (editor+) -> `DocsTools.call` -> `DriveActions` (validates
  arguments, checks the Drive connection) -> `DriveClient` -> Google. Then `DriveActions` asks for a sync through
  `job/SyncNow.request(tenantId, driveConnector)`, the same entry point as the Sources page's *Sync now* (Cloud Run
  Job when hosted, in the request on HTTP transport, a background thread on the laptop). No new sync code; the
  write never touches the `document` table directly.
- **Drive calls** (`GoogleDriveClient`, all with `supportsAllDrives=true`, response fields
  `id, name, mimeType, webViewLink, parents`):
  - create without text: `files.create` with metadata `{name, mimeType, parents}`.
  - create a Doc with text: `files.create` multipart upload, metadata mimeType
    `application/vnd.google-apps.document`, media `text/plain` or `text/markdown` (UTF-8). Drive converts it.
  - copy: `files.copy(fileId)` with `{name?, parents?}`.
  - move: `files.get(fileId)`, then `files.update(fileId)` with `addParents=<new>` and
    `removeParents=<all current parents>` and an empty body. When the new folder is already the only parent,
    no update is sent. Moving into `root` first calls `files.get("root", fields=id)` to find My Drive's real id,
    because Drive reports parents by real id.
- **Errors.** `GoogleDriveClient.translate` keeps its rules (401 or `invalid_grant`: reconnect) and adds: a 403
  whose reason is `insufficientPermissions` or `ACCESS_TOKEN_SCOPE_INSUFFICIENT` becomes
  `SourceAccessException(WRITE_SCOPE_MESSAGE)`; a 403 `insufficientFilePermissions` becomes
  `IOException(NO_PERMISSION_MESSAGE)`; a 404 becomes `IOException(NOT_FOUND_MESSAGE)`; any other HTTP error of a
  write becomes `IOException("Google Drive did not accept the request: <Google's reason code>")` (reason code
  only, sanitised like `HttpGoogleOAuth.errorCode`). `DriveActions` returns these messages and every
  `SourceAccessException` unchanged as the tool error, with one exception: a `SourceAccessException` whose message
  is `GoogleDriveClient.NOT_CONNECTED_MESSAGE` (the grant was removed while the call ran) becomes C13's
  not-connected text; any other `IOException` (a network failure) becomes the
  "could not be reached" text. Texts are in C13 and are public constants on `GoogleDriveClient`.
  > **Assumed:** copying a folder is refused by Drive with a 4xx whose reason code is passed on; tools0 does not
  > look the file up first.
- **Scope.** `GoogleOAuth.DRIVE_SCOPE` = `https://www.googleapis.com/auth/drive`; `HttpGoogleOAuth.SCOPES` =
  `DRIVE_SCOPE + " openid email"`. `Grant.canReadDrive()` is true for `drive` or `drive.readonly`;
  `Grant.canWriteDrive()` only for `drive`. The Sources callback still checks `canReadDrive()`.

## Workspace delegation (SMA-185)

Behaviour is C14. One place decides which service account key acts and whom it may act as:

- **Key resolution.** `GmailConnection.keyJson(tenantId)`: the tenant's own pasted key (`source_credential` of the
  `GMAIL` source) if stored, else tools0's own keyless service account from `tools0.google.delegation-service-account`
  and `tools0.google.delegation-client-id` (`TOOLS0_GOOGLE_DELEGATION_SERVICE_ACCOUNT`, `TOOLS0_GOOGLE_DELEGATION_CLIENT_ID`;
  plain env vars). For it `keyJson` returns `GmailKey.KEYLESS_PREFIX + email`, which is not a key: `GoogleTokenSource`
  sees the prefix and signs through Google instead (`JwtSigner`, real one `IamJwtSigner`: `POST
  iamcredentials.googleapis.com/v1/projects/-/serviceAccounts/{SA}:signJwt` with the runtime's Application Default
  Credentials, scope cloud-platform; then the signed JWT goes to `https://oauth2.googleapis.com/token`, grant type
  jwt-bearer). A refused `signJwt` is `OperatorSetupException`. Infrastructure: the service account has no project
  roles; the runtime account has `roles/iam.serviceAccountTokenCreator` on it; IAM Credentials, Admin SDK, Drive and
  Gmail APIs are enabled. `usesOwnKey`,
  `effectiveAccount`, `hasAccess` (own key, or tools0's key plus at least one verified domain) and `accessSourceId`
  (the Gmail source id when `hasAccess`) are the checks Gmail sync, status and the Sources page use.
- **Domains.** `GmailConnection.domains/setDomains/onVerifiedDomain/mayActAs`: verified domains live in
  `source.config.domains` of the tenant's own `GMAIL` source row, so one tenant's list can never apply to another.
  `mayActAs`: own key, or an email on a verified domain. Consumer domains are never stored.
- **Check.** `source/gmail/WorkspaceAccess.check` (POST `/admin/sources/workspace/check`, `WorkspaceController`,
  panel `WorkspacePanel`): the three scopes are tried with `TokenSource.token(key, adminEmail, scope)`; the directory
  (`GmailClient.directory`) adds the other domains of the same Workspace when its scope works.
- **Drive.** `source/drive/DriveDelegation.actAs(tenantId, email)` (active key, email on a verified domain) and
  `token(tenantId, subject)` (a `drive`-scope token from `TokenSource`, cached until 2 minutes before expiry).
  `DriveClient` write methods take `Optional<String> actAs`; `GoogleDriveClient.writer` builds a Drive client whose
  requests carry that token, else the OAuth client. The caller's `Zer0Tokens.Identity` flows
  `McpController` -> `DocsTools.call(..., identity)` -> `DriveActions.call(..., identity)`.
- **Errors.** `GoogleTokenSource.refused(subject, scope, e)` names the Drive scope when Google answers
  `unauthorized_client` for it (`GoogleTokenSource.driveDelegation`); `translateWrite(e, delegated)` words 401, 403 and
  404 for a delegated call.
- **Config.** `tools0.google.delegation-service-account` and `tools0.google.delegation-client-id`: optional plain
  environment variables in `deploy/deploy.sh`. No secret.

## Gmail attachments to Drive (SMA-186)

Behaviour is C15. `/mcp` -> `McpIdentityGate` (`gmail_save_attachment_to_drive` editor+) -> `DocsTools.call(..., identity)`
-> `mcp/GmailActions` -> `GmailClient` (`messageIds`, `attachments`, `attachment`; as the caller's mailbox with
`GmailConnection.keyJson`, after `hasAccess` and `mayActAs` checks) and `DriveClient.uploadFile(..., actAs)`
(`DriveDelegation.actAs`). Gmail calls: `GET /gmail/v1/users/{email}/messages?q&maxResults`, `.../messages/{id}?format=full`
(attachments are parts with a file name and `body.attachmentId`), `.../messages/{id}/attachments/{attachmentId}`
(`data` base64url, decoded and size-checked against 25 MB). Drive call: `files.create` with `uploadType=resumable` (metadata
`{name, parents, mimeType = Google format when converting}`, then the session URI, then the bytes in chunks; Drive documents
multipart only up to 5 MB), `supportsAllDrives=true`. The index
follows as for the Drive tools (`DriveActions.index`).

## Hosting

tools0 is deployed to Cloud Run (project `ai-agent-boilerplate0`, `us-central1`) as a scale-to-zero service (max one
instance) on the shared Cloud SQL Postgres instance, with its own role and database. The database is created by the
app at first boot (`TOOLS0_AUTO_CREATE_DATABASE`, `config/DatabaseBootstrap`, run from an `EnvironmentPostProcessor`
before the DataSource exists). Slack reaches it over HTTP events (`TOOLS0_SLACK_TRANSPORT=http`); syncs and the weekly
digest run as Cloud Run Jobs triggered by Cloud Scheduler (`TOOLS0_INTERNAL_SCHEDULER=false`); the service and jobs run
as the service account `tools0-run`, secrets come from Secret Manager (`--set-secrets`, version `latest`) and the other
settings are plain environment variables from a GitHub environment. `/admin/**` and `/` need Sign in with Google via Zer0, the
service refuses to start without the Zer0 settings, and `/health` returns only status and version. See the README
section "Deploying to Cloud Run" and `deploy/deploy.sh`.

**Scale to zero.** The service has request-based CPU, so CPU is throttled to almost nothing whenever no request is in
flight; nothing may run after a response. Consequences, all in code:

- *Hold-open.* With `tools0.slack.transport=http`, `SlackEventsController` verifies the signature, runs the handler
  path and waits for the `CompletableFuture` the handlers return (`QuestionHandler`, `ReactionHandler`,
  `ActionHandler` all return one that covers the whole answer, the thumbs-down prompt and draft buttons) for at most
  `tools0.slack.hold-open-seconds` (270, under Cloud Run's 300 s) and only then answers 200 with an empty body.
  `url_verification` answers at once. A request with `X-Slack-Retry-Num`, or an event id already accepted (finished or
  in flight; one `seen` map covers both) is answered 200 at once and not run again; per-conversation ordering stays in
  `QuestionHandler.enqueue`. Slack gives up after 3 s and retries; that is expected.
- *Cold start.* The first event may arrive while the instance is still starting. `SlackGateway.tenantOf` registers the
  pilot workspace on demand (`auth.test` then `LocalSlackPilot.register`, single-flight, remembered, failures retried at
  most every 30 s) when the team id is unknown and a pilot bot token and signing secret are set; the same registration
  also runs in the background at startup.
- *One switch for timers.* `config/SchedulingConfig` (`@EnableScheduling`, created only while
  `tools0.scheduler.enabled` is true) is the only place scheduling is switched on, and it owns the startup sync. Off, no
  `@Scheduled` method (source sync, weekly digest) runs.
- *Jobs.* `Tools0Application.main` hands `--tools0.job=sync|digest` to `job/JobRunner`: non-web context, no Slack
  listener (`tools0.slack.transport=none`), scheduler off, run `job/JobTasks`, exit 0 when the job ran (a source failure
  is a `sync_run` row, not a job failure), 1 when it crashed, 2 for bad arguments. `sync` registers the pilot workspace
  when a bot token is set, then runs `SyncScheduler.syncAll` (every active tenant, every configured connector), optionally
  narrowed by `--tools0.job.tenant` / `--tools0.job.source`; `digest` is `DigestService.runOnce` (once per week per tenant).
- *Cross-process sync guard.* `SyncService` takes a Postgres session advisory lock
  (`pg_try_advisory_lock(hashtext('tools0-sync'), hashtext('<tenant>:<source>'))`, `source/SyncLock`) on a dedicated
  connection for the whole run, in addition to the in-process guard; a run that cannot get it is skipped. "Is a sync
  running" on the Sources pages is derived from `sync_run` (RUNNING and younger than 3 hours); an older RUNNING row is
  shown as Interrupted and kept.
- *Sync now.* With `TOOLS0_SYNC_JOB_NAME` set the button calls `job/JobLauncher` (`CloudRunJobLauncher`: metadata-server
  token, then Cloud Run Admin API `jobs/{job}:run` with args overrides for that tenant and source). With
  `transport=http` and no job name it syncs inside the request. Otherwise (the laptop pilot) it syncs on a thread as
  before.
