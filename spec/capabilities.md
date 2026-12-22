# Capabilities

Each capability lists its behaviour and the phase that delivers it (see `roadmap.md`).

## C1. Slack conversation (Phase 1)

- **Triggers.** An `app_mention` in a channel tools0 is in. Any message in a DM with
  tools0. Any reply in a thread where tools0 has already answered (no @mention needed).
- **Ignored.** Messages from bots (including tools0), message edits and deletions, channel
  joins, and thread replies in threads tools0 has not answered.
- **Threading.** A channel answer is always posted in the thread of the triggering
  message (a new thread if the mention is top-level). A DM answer is posted in the DM,
  unthreaded, unless the user wrote inside a DM thread.
- **Status line.** tools0 immediately posts a status message ("Searching your docs…"), updates
  it in place as tools run ("Reading *Pricing 2026*…"), then replaces it with the answer.
  Updates are throttled to one per second. Everything in a status line (titles, search words) is escaped for
  Slack and titles and queries are cut to 80 characters.
- **Answer layout.** Answer text with `[n]` markers; a Sources section listing each
  cited document as a numbered link with its quoted snippet as a block quote; for low
  confidence a visible "Low confidence" note; suggested people when present; up to three
  follow-up questions as buttons. Clicking a follow-up button asks that question in the
  thread on behalf of the clicker.
- **Clarify / unknown.** A clarifying question is posted as plain text; the user's next
  reply in the thread continues the conversation. "I don't know" names what was searched.
- **Empty mention.** "@tools0" with no text gets a one-line hint on how to ask.
- **Failures.** If answering fails, the status line becomes a short apology; nothing is
  left spinning. If the knowledge base is empty, tools0 says no sources are synced yet.
- **Concurrency.** Questions are handled off the Slack event thread; the event is
  acknowledged within 3 seconds. Duplicate event deliveries are de-duplicated.
- **Logging.** Every question and answer is stored as an interaction with who asked,
  where, citations, token usage, cost and duration.

## C2. Google Drive knowledge (Phase 1)

There is no service account. An admin connects Drive from the dashboard.

- **Connect with Google.** On the Sources page the admin clicks *Connect Google Drive*,
  signs in with Google and grants Drive access (the full Drive scope since SMA-180, so the
  Drive write tools of C13 work; syncing still only reads). tools0 stores the resulting
  refresh token encrypted, per tenant, and shows which Google account is connected.
- **Choose what to index.** After connecting, the admin browses their Drive on the
  Sources page — My Drive folders, folders shared with them, and shared drives — opens
  folders to go deeper, and ticks the folders to index. Everything inside a chosen
  folder is included, recursively. Nothing is indexed until at least one folder is
  chosen. The selection can be changed at any time.
- **Check access.** For the current selection the page shows each folder's name and how
  many indexable files tools0 found in it, without waiting for a sync.
- **Sync now.** A button starts a sync immediately; the page shows it running and then
  the result. Syncs also run at startup and every 15 minutes (hosted: as the Cloud Run Job `tools0-sync` started by Cloud
  Scheduler; `TOOLS0_INTERNAL_SCHEDULER=false` turns the in-process timers off, and "Sync now" then starts the job).
- **Disconnect.** Removes the stored grant and marks the source's documents deleted so
  they drop out of answers.
- **Types.** Google Docs, Sheets and Slides (exported to text / CSV), PDFs, and plain
  text / Markdown / CSV files. Other types are counted as skipped. Files over 20 MB and
  trashed files are skipped. Folders are traversed, not indexed.
- **Sync behaviour.** Unchanged files (same modified time) are not re-downloaded. Files
  no longer inside a chosen folder are marked deleted and drop out of search. One failed
  file never aborts a run. If Google rejects the stored grant (revoked or expired), the
  run fails with a clear "reconnect Google Drive" message and nothing is deleted.
- **Sync log.** Each run records counts (added, updated, removed, skipped, failed) and
  any error. Recent runs are listed on the Sources page.
- **Stored per document.** Title, type, link, owner name and email, modified time, full
  extracted text.
- **Setup needed once per deployment.** A Google OAuth client (`TOOLS0_GOOGLE_OAUTH_CLIENT_ID`,
  `TOOLS0_GOOGLE_OAUTH_CLIENT_SECRET`) with redirect URI
  `<TOOLS0_PUBLIC_URL>/admin/sources/google/callback`, and `TOOLS0_ENCRYPTION_KEY`. When
  any is missing the Sources page explains what to set instead of showing the button.
- **Admin access.** Pages under `/admin` (and the status page `/` of a single-company deployment) require
  "Sign in with Google" via Zer0 with the tools0 role `admin` (spec/zer0-identity.md). There is no password and
  no local-machine shortcut.

## C3. Cited answering (Phase 1)

Defined in `agent.md`: agentic search, verified quotes, confidence, follow-ups,
clarifying questions, honest "I don't know", suggested people, conflict handling.

## C4. Status page (Phase 1)

`/` shows: a link to the Sources page; connection state, with the reason when one is off, for every component: Database, Slack, Anthropic, Google Drive, Gmail, Linear, Trello, Grain, Slack history and Figma;
document count; last sync run; number of questions answered. `/health` returns JSON
`{"status":"ok", "version": ..., ...}` with the same component states (`"error"` and HTTP 503 when the database is down). No secrets are shown.

## C5. Feedback and corrections (Phase 2)

- 👍 and 👎 reactions on a tools0 answer are recorded per user (a changed reaction updates
  the row, a removed one deletes it). Reactions on other messages, other emoji and tools0's
  own reactions are ignored. The first 👎 on an answer makes tools0 ask in thread what was
  wrong; it asks once per answer and then waits up to 24 hours for the reply.
- A thread (or DM) reply that corrects tools0 is stored as a pending correction with author,
  the question that was answered, tools0's answer and the corrected fact. A reply is checked
  only when a "what was wrong?" prompt is waiting or it contains a phrase like "that's
  wrong", "actually," or "should be"; one small model call then decides correction or
  question. A question, or a failed call, is answered normally. tools0 thanks the author and
  says an admin will review it.
- An admin approves (optionally editing the wording), rejects or later un-approves
  corrections on the dashboard. Only approved corrections influence answers.
- Before answering, up to three approved corrections that share keywords with the question
  are put in front of the model; they outrank documents and are recorded on the
  interaction. An answer shaped by one says so: "per Arjun's correction on 2 Nov". A
  correction made in a DM is credited to "a teammate" and its question is never passed on.

## C6. Admin dashboard (Phase 2, grows each phase)

Protected by an admin password. A shared top navigation links the pages: Sources (sources
and sync log), Corrections (pending corrections, unhappy answers, reviewed corrections) and
Costs (this month against the cap, a table per day for 30 days, the ten most expensive
questions this month). Questions asked in a DM are shown anonymously in the unhappy
answers list and on the Costs page. The status page shows how many corrections are pending.
(Later: insights.)

Connecting Google Drive from the dashboard is delivered in Phase 1 (C2); Linear and Trello
(Phase 3, C7) have their own sections on the same page, and the page shows document counts per
source kind. Later sources get the same connect, check access and sync-now treatment.

## C7. Linear and Trello (Phase 3)

Linear issues, projects and documents and Trello boards and cards are shared knowledge, in
the same index as Drive. tools0 can also create one new Linear issue or Trello card from a
Slack thread, only after the asker confirms. It never edits or deletes anything in either tool.

- **Connect.** On the Sources page the admin pastes a Linear personal API key (`lin_api_…`);
  Trello is not connected here (it comes from Zer0, see below). tools0 tests the key with one call and stores it only if
  Linear accepts it, AES-256-GCM encrypted per tenant (`TOOLS0_ENCRYPTION_KEY`) in
  `source_credential.encrypted_secret`. It is never logged or shown again; the page shows
  that a key is set and the workspace or account name the test call returned. No new
  environment variable is needed.
- **Choose.** Teams (Linear) or boards (Trello) are ticked from a list fetched with the
  credentials and saved in `source.config` as `{"teams":[{id,key,name}]}` or
  `{"boards":[{id,name}]}`. Nothing is indexed until at least one is chosen; clearing the
  selection removes what was indexed.
- **Check access, Sync now, Disconnect** work as for Drive: counts of issues or cards found
  for the selection (capped at 2,000), an asynchronous sync, and a disconnect that deletes the
  secret and marks the source's documents deleted. The last five sync runs are listed.
  Syncs also run at startup and every 15 minutes (hosted: as the Cloud Run Job `tools0-sync` started by Cloud
  Scheduler; `TOOLS0_INTERNAL_SCHEDULER=false` turns the in-process timers off, and "Sync now" then starts the job). Document counts per source kind are shown
  on the Sources page.
- **Documents.** One document per Linear issue (`issue:<id>`, title `ENG-12: <title>`),
  project (`project:<id>`) and Linear document (`doc:<id>`, only those attached to a project
  of a chosen team); one per Trello card (`card:<id>`) and per board (`board:<id>`, with its
  description and its lists with card counts). The text starts with labelled fields (Status,
  Assignee, Project, Labels, Priority, Due; for cards Board, List, Labels, Members, Due) and
  continues with the description, checklists (✓ / ☐) and comments. Owner is the assignee
  (else creator or lead) or the first card member; modified time is `updatedAt` or
  `dateLastActivity`. Unchanged items are not rewritten.
- **Failures.** A rejected key fails the run with "Linear rejected the API key.
  Reconnect Linear on the Sources page." (Trello's wording is below) and deletes nothing. Rate limits are waited out a bounded
  number of times, then the run fails and deletes nothing. A board that cannot be read fails
  the run naming the board. One item that cannot be rendered is counted as failed and keeps its
  stored copy.
- **Status page.** Components `Linear` and `Trello`: OFF "not connected — connect it on the
  Sources page" / OFF "connected, nothing chosen yet" / DOWN with the last failure / UP with
  document count and last sync.
- **Creating.** When a source is connected with something chosen, the model gets
  `list_linear_teams` / `create_linear_issue` or `list_trello_boards_and_lists` /
  `create_trello_card`. A create tool only stores a `pending_action` row. tools0 then posts a
  draft in the thread (kind, target, title, description excerpt) with **Create** and
  **Cancel** buttons. Only the person who asked can click; a draft older than an hour is
  expired; a double click creates exactly one item; success replaces the draft with a link,
  failure shows a plain apology and records the error on the row. Creation is the only write
  tools0 makes to Linear and Trello (`issueCreate`, `POST /cards`), here and over MCP (spec/mcp.md).
- **Trello from Zer0 (SMA-219, replaces the Trello parts above).** Trello is no longer connected with a pasted key
  and token. tools0 borrows Trello's key and a token from Zer0 per call (spec/mcp.md): MCP tools with the person's
  identity, the sync and the Sources page with the Zer0 tenant as subject (`trello:read`). The Sources page's Trello
  section says "Trello comes from Zer0", shows the Trello account Zer0 reports or Zer0's refusal, and keeps the
  board choice, Check access and Sync now; it has no key form and no Disconnect. A Trello 401 fails the run with
  "Trello refused Zer0's connection. Ask a Zer0 admin to reconnect Trello in Zer0."; a Zer0 refusal with "Zer0 did
  not lend Trello to tools0: <Zer0's sentence>"; both delete nothing. Status: OFF "from Zer0, no boards chosen yet —
  choose them on the Sources page", UP "from Zer0, waiting for first sync", then as above. The Slack bot no longer
  drafts Trello cards (a write needs the person's Zer0 identity): it says to ask Zer0. A key and token stored by an
  earlier tools0 are deleted by migration V13; Zer0, not tools0, decides who may write (`trello:write`).

## C8. Grain and Slack history (Phase 4)

Grain notes and transcripts as shared knowledge (Phase 4b, built). Slack public channels as shared
knowledge; private channels as restricted knowledge visible only when every audience member
is in that channel. Introduces the audience filter (Phase 4a, built). **Public-channel rule:** restricted
knowledge is used only in DMs and in private channels (and group DMs) where every member is entitled; a public
channel, or a channel whose privacy cannot be determined, only ever gets shared knowledge (see `spec/agent.md`).

**Slack history (built).** Source `Slack history` (kind `SLACK`), using the bot token already in
settings. The admin ticks channels on the Sources page; nothing is indexed until one is chosen.
A public channel is joined if needed (`conversations.join`); a private channel must already have
had tools0 invited, otherwise the page says "invite @tools0 to #name" and the run counts it skipped.
Per channel, the last `tools0.slack-history.days` days (default 180) become one document per thread
(`thread:<channel>:<root_ts>`, root plus replies) and one per channel per UTC day for messages
outside threads (`day:<channel>:<yyyy-mm-dd>`), as lines like `[2026-11-02 10:15] Priya: text` with
mentions resolved to names, links as `text (url)` and entities decoded. Joins/leaves and other
non-conversation messages and tools0's own messages are skipped; file titles are included as text; the
current content is re-rendered each time, so deleted messages disappear. The first run of each UTC day
reads the whole window; the runs in between read from the last clean run minus a day and re-read
threads whose latest activity is newer than the stored document. Slack rate limits (HTTP 429) are
waited out as `Retry-After` says, a bounded number of times. Public-channel documents are shared;
private-channel documents are restricted to the channel's current members. A de-selected, archived or
inaccessible channel has its documents removed at the next sync. One failing channel or thread is
counted and never aborts the run. DMs and group DMs are never indexed.

**Grain (built).** Source `Grain` (kind `GRAIN`, shared knowledge, assumed by the owner). The admin
pastes a Grain access token (a workspace token sees every recording of the workspace, a personal token
only the user's own) on the Sources page. tools0 tests it once with `GET /token-info`, stores it only if
Grain accepts it, AES-256-GCM encrypted like Linear's key, and shows the account name the test returned.
The page has Check access (count of recordings in the window, capped at 2,000), Sync now, the last five
runs and Disconnect. Only recordings that started in the last `TOOLS0_GRAIN_HISTORY_DAYS` days
(`tools0.grain.days`, default 365) are indexed; a recording that leaves the window or disappears from Grain
is marked deleted at the next sync. One document per recording (`recording:<id>`, title the recording
title or `Meeting <date>`, mime `application/vnd.grain.recording`, owner the first recorder, modified time
the recording's end time): labelled Date, Duration, Participants, Recorded by and Link, then the AI
summary, action items and highlights as Grain provides them, then the transcript as
`[hh:mm:ss] Speaker: text` with consecutive lines by one speaker merged. Details and transcript are fetched
only for recordings whose list-level time changed. A recording whose transcript is not ready is indexed
with what exists and looked at again at each sync for 7 days. Grain's rate limit (429 with `Retry-After`) is
waited out a bounded number of times. A rejected token fails the run with "Grain rejected the access token.
Reconnect Grain on the Sources page." and deletes nothing; one failing recording is counted and never aborts
the run. Status page component `Grain`. tools0 only reads from Grain.

## C9. Gmail (Phase 5)

**Built.** Source `Gmail` (kind `GMAIL`, visibility `SHARED` at source level; **every document is
restricted**). Each mailbox is private to its owner: mail is used only when every person who will see
the answer is a principal of the document, in practice the owner's own DM with tools0.

**Credential.** A Google *service account* key (JSON) pasted by the admin on the Sources page (domain-wide
delegation is the only way an admin can connect every mailbox; the Drive flow stays OAuth). Validated as a
service-account key (`type`, `client_email`, `private_key` readable, numeric `client_id`) and stored whole,
AES-256-GCM encrypted, in `source_credential.encrypted_secret`. It is never logged, echoed or rendered: the
page shows only the service account's email and client ID (with setup steps for the Workspace Admin console:
Domain-wide delegation, scope `gmail.readonly`, plus `admin.directory.user.readonly` only for the directory
import). tools0 is strictly read-only toward Gmail and the directory.

**Mailboxes.** `source.config` = `{"mailboxes":[{"email","viewers":[...]}], "adminEmail": "..."}`. The admin
types addresses (one per line, validated, must be on a domain) or gives an admin email and loads people from
the Admin SDK (`users.list`, non-suspended) and ticks them. Per mailbox an optional "also visible to" list
(shared inboxes). Nothing is indexed until at least one mailbox is chosen. **Check access** makes one
`users/{email}/profile` call per mailbox and shows a tick with the message count or the plain reason
(delegation not authorised, Gmail API not enabled, not found, suspended).

**Client.** `GmailClient` (network edge) and `HttpGmailClient` on plain REST (`java.net.http` + Gson, no Gmail
library). Access tokens for `sub=<mailbox>` come from google-auth's `ServiceAccountCredentials` behind a
`TokenSource`, cached per mailbox until two minutes before expiry. Calls: `threads.list` (`q`, `maxResults`,
`pageToken`), `threads.get?format=full`, `getProfile`, directory `users.list`. 429, 5xx and rate-limit 403s are
waited out as `Retry-After` says, a bounded number of times. Errors are mapped to plain messages; nothing
contains a key, token or URL.

**Connector.** One document per thread from the last `tools0.gmail.days` days (`TOOLS0_GMAIL_HISTORY_DAYS`,
default 90) matching `after:<epoch> -in:spam -in:trash -in:draft -category:promotions -category:social
-category:forums`. `external_id` `gmail:<mailbox>:<threadId>`; title the subject (`(no subject)`); body the
messages in order, each with From/To/Cc/Date then its text (plain preferred, else HTML converted; quoted
`>` lines, "On ... wrote:" tails and short `-- ` signatures trimmed; attachment names listed, never fetched),
capped at about 100,000 characters; `url` `https://mail.google.com/mail/u/<mailbox>/#all/<threadId>`; owner the
mailbox; `modified_at` the last message; mime `application/vnd.google.gmail.thread`; principals the mailbox
plus its viewers, lowercase. A thread's Gmail `historyId` is stored in `document.version` (V6) and a thread is
re-fetched only when it changes. Principals are refreshed on every run (`refreshAccess`), so a removed viewer
loses access at the next sync even for unchanged threads; threads no longer listed, and all mail of a mailbox
that is no longer chosen, are marked deleted. A rejected delegation skips that mailbox (reason shown on the
page, counted failed); a failing thread or mailbox never aborts the run; a rejected or unreadable key fails
the run and deletes nothing. Status component `Gmail`.

**Matching to Slack.** Mailbox principals are emails, so the Slack app needs `users:read.email`; when a
person's email is unknown their mail is hidden from them. Mail is used in a DM with the owner or viewer and in
a private channel whose every member is a principal, never in a public channel. The key's `token_uri` must be
Google's (`https://oauth2.googleapis.com/token`, or absent): any other value is refused at paste time and the
token endpoint is forced to Google's whatever a stored key says; key fields over 500 characters are refused.

**Admin dashboard.** Answers that cited a restricted document are never rendered on admin pages (see
`spec/agent.md`, "Admin pages and private answers").

## C10. Proactive and insights (Phase 6)

In opted-in channels tools0 offers an answer when it recognises a repeat question. It
flags answers that rely on a stale document and lets an admin nudge the owner. Insights
(a dashboard page and an optional weekly digest) report top themes, knowledge gaps and the
stale documents people rely on; DM questions and questions from private or unknown-privacy channels (`conversation.channel_private` is not `false`) are only counted: never sent to the themes model, quoted or reflected in a label.

**Repeat-question answers.**

- Opt-in per channel on `/admin/channels` (`channel_setting.proactive`, default off).
- Considered only for a top-level message in an opted-in channel: not a thread reply, a bot,
  a subtype, an @mention, a DM or group DM, nor a message that already has replies; and only when it reads
  like a question (contains `?` or starts with a question word, 4 to 600 characters, not just a
  link).
- Gates: monthly budget not used up, at most `TOOLS0_PROACTIVE_MAX_PER_HOUR` offers per channel
  per hour, two minutes between offers, a bounded number of judged messages per channel per hour, a
  channel is quiet for a day after a 👎 on one of its unprompted answers, and one `proactive_offer` row per
  message (never twice).
- Candidates: full-text match (OR-style, ranked, minimum rank, top 3) against past questions of the tenant
  that were asked in a channel, answered (kind ANSWER) with MEDIUM or HIGH confidence, got no 👎, did not
  use a private source, and were not asked in the same thread. DM questions are never the corpus. A question
  whose unprompted answer got a 👎 is retired as a candidate.
- If there are candidates, one cheap model call (`submit_judgement`: `same`, `reason`) decides whether the new
  message is essentially the same question. Its cost goes to `usage_log`, which counts toward the cap.
- If yes, the normal agent runs on the new question with the channel's audience (the same access rules as an
  @mention). The answer is posted in a thread on the person's message under the lead line "This looks like
  something we've covered before. Here's what I found:", logged as an interaction (so reactions and
  follow-ups work) and linked from the offer. It is posted only when it is an ANSWER with sources and at least
  medium confidence; otherwise tools0 says nothing (no status line, no apology) and the cost goes to `usage_log`.
  Any failure at any step means silence.

**Stale documents.** After an answer that cites documents, each cited document whose `modified_at` is
older than `TOOLS0_STALE_DAYS` (default 365) is recorded in `stale_flag` (once per answer and document; private
documents are not recorded). The renderer, not the model, adds under the sources: ":hourglass: Based on a
document last updated <month year>. It may be out of date." using the oldest stale cited document. On the
Insights page an admin can press **Ask the owner to review**: the owner's email is resolved to a Slack user
(`users.lookupByEmail`) and sent a short DM with the title, date and link, at most once per document in 14
days; if the owner cannot be resolved the page says so. Admin-initiated only.

**Insights** (`/admin/insights`, last 7, 30 or 90 days): totals, top themes (one batched model call over at
most 300 distinct questions of 200 characters each, cached six hours in `tenant_setting`, **Refresh** at most every ten
minutes; DM and private-source questions are sent without ids so they count but are never quoted or chosen
as examples), knowledge gaps (UNKNOWN, LOW confidence or 👎; grouped by normalised text with a count; DM
questions shown only as "N questions asked privately", private-source questions as "Question not shown (private
source)"), stale documents people rely on, and repeat-question stats.

**Weekly digest.** `@Scheduled` on `TOOLS0_DIGEST_CRON` in `TOOLS0_TIMEZONE`, posted to the channel stored in
`tenant_setting` (nothing until an admin picks one), once per week, skipped when the budget is used up;
**Post digest now** posts at once. It holds totals, themes with counts, the top 5 gaps (public-channel questions
only) and the top 5 stale documents; never DM text, asker ids, private-source content or private-channel questions.

## C11. Multi-tenant onboarding (Phase 7)

Slack OAuth install, HTTP events, per-tenant credentials stored encrypted, self-serve
source connection. Delivered in two parts.

**Phase 7a: foundations and isolation (delivered).** A second company can be served by the same deployment
without any cross-tenant leakage; the pilot keeps working unchanged (Socket Mode with the `.env` Slack tokens,
one admin password, one configured tenant).

- The tenant is explicit everywhere: from the signed-in `AdminPrincipal` on admin pages, from the event's
  workspace (`team_id`) for Slack, from a loop over active tenants for scheduled jobs. No code assumes a single
  global tenant.
- A Slack workspace registry (`slack_installation`, bot token encrypted at rest) and a Slack client per tenant;
  events from an unregistered workspace are ignored.
- Per-tenant monthly budget (`tenant.monthly_budget_usd`: NULL uses the global `TOOLS0_MONTHLY_BUDGET_USD`, 0
  means no budget at all and refuses every question; a company that installs itself starts with
  `TOOLS0_NEW_TENANT_BUDGET_USD`, default 5, the pilot tenant with the global default), and tenant suspension (questions refused politely, syncs and jobs skipped).
- Composite foreign keys so the database refuses cross-tenant references, a full tenant-predicate audit, and a
  two-tenant test suite that proves isolation for search, answers, corrections, feedback, conversations,
  proactive answers, stale flags, insights, digest, costs, budgets, sync, credentials, the Slack registry,
  Slack event handling and the admin pages.
- Not in 7a: there is still no way to *add* a tenant or its Slack workspace through the product (tenants and
  installations are created in code or SQL), and the only admin sign-in is the pilot's.

**Phase 7b: self-serve onboarding (delivered).** Enabled by setting `TOOLS0_SLACK_CLIENT_ID`,
`TOOLS0_SLACK_CLIENT_SECRET` and `TOOLS0_SLACK_SIGNING_SECRET` (multi-tenant mode, which also wants a public https
`TOOLS0_PUBLIC_URL`); with them blank the pilot behaves exactly as before.

- **Add to Slack.** `GET /slack/install` redirects to Slack's OAuth v2 page with the bot scopes (one list,
  `SlackScopes`, checked by a test against both manifests) and a single-use state bound to the browser session
  (10 minutes). `GET /slack/oauth/callback` exchanges the code behind the `SlackOAuth` interface, then creates a
  tenant for the workspace (slug from the team name, unique) or renews the installation of the tenant that already
  has it, keeping its data. The bot token is stored encrypted (`SlackWorkspaces.register`). The installer's email
  (users.info) becomes the first admin. A suspended tenant is never reactivated by a reinstall. The installer gets
  a welcome DM (failure tolerated). `app_uninstalled` and `tokens_revoked` (bot token) mark the installation
  revoked (`slack_installation.revoked_at`): nothing is served for it, the tenant and data stay.
- **Events over HTTP.** `POST /slack/events` and `/slack/interactions` verify `X-Slack-Signature` (HMAC-SHA256 of
  `v0:<timestamp>:<raw body>`, constant-time compare, 5-minute window; failure is a bare 401) on the raw bytes
  before parsing anything. Verified requests get 200 at once and are handled on virtual threads; the payload is
  parsed with the Slack SDK model classes and passed to the same `SlackGateway` methods the Socket Mode handlers
  call, which resolve the tenant by `team_id` (unknown or revoked: ignored). `url_verification` returns the
  challenge; Slack retries are dropped by event id and by the handlers' own de-duplication. Socket Mode runs only
  when `TOOLS0_SLACK_APP_TOKEN` and the bot token are set (the pilot) and `TOOLS0_SLACK_TRANSPORT` is `socket` (the
  default); both transports may coexist in multi-tenant mode.
- **Single-company HTTP transport (hosted, scale to zero).** `TOOLS0_SLACK_TRANSPORT=http` with the bot token and
  `TOOLS0_SLACK_SIGNING_SECRET`: no Socket Mode; `/slack/events` and `/slack/interactions` serve the one company
  (blank signing secret rejects everything); `/slack/install` stays off unless multi-tenant mode is on. The
  request is held open until the handler has finished, at most `TOOLS0_SLACK_HOLD_OPEN_SECONDS` (default 270), because
  work after the response is frozen on request-based CPU; Slack's retries and duplicates of an event in flight get 200
  at once. An event from the not-yet-registered pilot workspace registers it on demand instead of being dropped.
  Status: `events over HTTP (signing secret set)`, OFF without the token or secret, DOWN when registration fails.
- **Admin sign-in.** Admins sign in with Google via Zer0 only (spec/zer0-identity.md); Sign in with Slack for admins
  and the per-tenant admin email list were removed. The `AdminPrincipal(tenantId, name, email, zer0Subject)` lives in
  a server-side session (id rotated at sign-in, `HttpOnly`, `SameSite=Lax`, `Secure` on https, 8-hour idle timeout
  and a 12-hour absolute lifetime); `POST /admin/logout` ends it. The install and sign-in pages and their callbacks
  are limited to 30 requests a minute per address (the forwarded address counts only for connections from this
  machine), and only a request that starts a flow creates a session. Browsers without a session are redirected to
  `/admin/login`, other clients get 401. A suspended tenant's admins see only a suspended page. The session's
  tenant is the only tenant any admin page or form can touch.
- **Landing page and Start.** `/` is a public landing page with **Add to Slack** and **Sign in**, and `/health`
  returns only `{"status":"ok","version":"<short sha>"}`. `GET /admin/start` is the company's checklist (Slack connected, each source's
  status with a link, inviting tools0, a sample question, the budget) and says that admins are managed in Zer0.
- **Links and unfurling.** A link in a model-written answer stays a link only when it is https and leads to the
  host of a cited document or to `slack.com`; any other URL is shown as code text. Posted messages set
  `unfurl_links` and `unfurl_media` to false (`chat.update` has no such option).
- **Manifests.** `slack/manifest-distributed.yml` (HTTP, `socket_mode_enabled: false`) next to the pilot's
  `slack/manifest.yml`; a test requires the same bot scopes and events.

Intentionally not built: per-tenant Anthropic keys (the operator's key and model bill are shared), billing or
plans, organization-wide (Enterprise Grid) installs, a super-admin console (per-tenant budget and suspension are
set in SQL), and Google Drive for other companies still depends on the shared Google OAuth client being an
External, verified app.

## C12. Figma (SMA-115)

**Built.** Source `Figma` (kind `FIGMA`, visibility `SHARED`). Read-only: tools0 never edits, comments on or
otherwise changes anything in Figma.

- **Access decision.** The files of the teams and projects an admin chooses are shared team knowledge, exactly
  like the Drive folders an admin chooses: anyone who asks tools0 may get an answer from them, in any channel.
  Figma's own per-file sharing is not mirrored (the token's owner sees what they see). An admin who does not want
  a project in answers does not tick it.
- **Connect.** On the Sources page the admin pastes a Figma personal access token (header `X-Figma-Token`), made
  under Settings, Security, Personal access tokens with read access to current user, file content, file versions,
  comments and projects. tools0 tests it with `GET /v1/me` and stores it only if Figma accepts it, AES-256-GCM
  encrypted per tenant in `source_credential.encrypted_secret` like Grain's token; the page shows the handle and
  email the test returned, never the token. No OAuth: the other connectors use pasted keys, and an OAuth app would
  need a Figma app registration per deployment. Figma tokens expire; a rejected token fails the run with
  "Figma rejected the access token (it may have expired). Reconnect Figma on the Sources page."
- **Choose.** Figma's API cannot list a person's teams, so the admin adds each team by its id or pastes the team's
  link (`.../files/team/<id>/...`); tools0 checks it with `GET /v1/teams/:id/projects` and stores its name (at
  most 20 teams). The page then lists every project of the entered teams to tick, plus one "Every project of
  <team>, new ones too" box per team. `source.config` = `{"teams":[{id,name,allProjects}],
  "projects":[{id,name,teamId}]}`. Nothing is indexed until something is ticked; removing a team drops its
  projects, and unticked projects' files are removed at the next sync.
- **Check access, Sync now, Disconnect** work as for the other tools: Check access counts the files of each
  chosen project (`GET /v1/projects/:id/files`), Sync now starts a sync (or the Cloud Run job), the last five
  runs are listed, and Disconnect deletes the token and marks every Figma document deleted. Syncs also run every
  15 minutes with the others.
- **Documents.** Per file two documents. `file:<key>` (title the file name, mime `application/vnd.figma.file`,
  owner the person who made the newest version per `GET /v1/files/:key/versions`, modified time the file's
  `last_modified`) with labelled File, Type, Project, Team, Last modified (with "by <who>"), Link and Pages, then
  per page a `Page:` line with its link and per top-level node (frame, section, component, group, or a text
  directly on the page) a `Frame:` (or Section, Component, ...) line, its link, and its text. `comments:<key>`
  (title `Comments: <file name>`, mime `application/vnd.figma.comments`, only when the file has comments): a
  summary line (threads, open, resolved), then each thread oldest first as `[date] author (open|resolved date):
  message`, the frame it is pinned to as a link, and replies indented. Links are
  `https://www.figma.com/design/<key>/<name>` (FigJam `/board/`, Slides `/slides/`) and add
  `?node-id=<page or frame id with ':' as '-'>` for a page, frame or pinned comment. Every document's `url` is the
  file link, so a citation opens the file; the agent can give a frame's link from the text.
- **Staying shallow.** `GET /v1/files/:key?depth=2` gives pages and top-level nodes only; the text under the
  top-level nodes comes from `GET /v1/files/:key?ids=<up to 50 node ids>`, a batch at a time, stopping once the
  file's text cap is reached or after 1,000 top-level nodes. Text is every `characters` field in the subtree
  (text layers; stickies and shapes in FigJam).
- **Cap and truncation.** At most `tools0.figma.max-chars` characters (`TOOLS0_FIGMA_MAX_CHARS`, default 100,000)
  of page and frame text per file, and the same for a file's comments. A cut is recorded in the document itself,
  as `[Truncated: this file has more text than tools0 indexes (100,000 characters). Open it in Figma for the
  rest.]`, and logged with the file key.
- **Incremental.** A file whose listed `last_modified` equals the stored modified time is not read again. Adding a
  comment does not change a file's `last_modified`, so the comments of an unchanged file are read again once per
  UTC day (the day is kept in the file document's `version` as `<figma version>;comments=<yyyy-mm-dd>`); a changed
  file always has its comments read again. Unchanged comment documents are not rewritten.
- **Failures and rate limits.** Every chosen team and project is listed before anything is written or deleted: a
  rejected token (401, or 403 "Invalid token" / "Token expired") or a team or project that cannot be read fails
  the run (naming the team or project) and deletes nothing. A token missing a scope gets a plain message. One file
  that cannot be read (403 Forbidden, 404, a bad reply) is counted failed and keeps its stored copy. HTTP 429 and
  500/502/503/504 are waited out as `Retry-After` says (or 5, 10, 20, 40 s), at most 4 times per call; a 429 asking
  for more than 60 s, or one still there after the retries, stops the run at once: what was already read is kept,
  the rest is read at a later sync, and the run fails with "Figma is limiting how fast tools0 can read ... N of M
  changed files were read". A missing last-editor (versions not allowed or not found) is not an error.
- **Configuration.** `tools0.figma.api-url` (`TOOLS0_FIGMA_API_URL`, default `https://api.figma.com`; tests point
  it at a local fake server) and `tools0.figma.max-chars`. No migration was needed.
- **Agent.** `FIGMA` is a `search_knowledge` source kind, the system prompt says what Figma documents hold, and the
  MCP `ask_docs` description lists Figma. Status page component `Figma`: OFF "not connected", OFF "connected,
  nothing chosen yet", DOWN with the last failure, UP with document count and last sync.
- **Not verified against real Figma.** Tests run the real HTTP client against a local fake Figma server built from
  the published API reference; the exact reply shapes, the 403 texts, the link format and real rate-limit
  behaviour can only be confirmed with a real token.

## C13. Drive document writes (SMA-180, Phase 8)

Zer0 can ask tools0 to create, copy (clone) and move Google Drive files over MCP. tools0 never edits the content
of an existing file, never renames one, never deletes or trashes anything and never changes sharing. Tool
arguments and results are in spec/mcp.md; the Drive calls in spec/architecture.md.

- **Who acts.** By default every write runs as the Google account the admin connected on the Sources page (C2):
  files tools0 creates or copies are owned by that account, or by the shared drive they land in, and tools0 can
  only reach what that account can reach. When Workspace delegation is set up (C14), a write runs as the person
  asking instead: their verified Zer0 email, when it is on the tenant's verified Workspace domain.
- **Who may ask.** Only a Zer0 identity with the tools0 role `editor` or `admin` (spec/zer0-identity.md). Zer0
  asks the person to confirm before it calls a write tool; tools0 runs the call as soon as it arrives.
- **Create** (`drive_create_file`). A Google Doc, Sheet, Slides file or folder with a name, in a folder given by
  id, else at the top of the connected account's My Drive. A Doc may start with text, plain or markdown; Drive
  converts it into the Doc (markdown headings, lists and links become Doc formatting). Sheets, Slides and folders
  start empty.
- **Copy** (`drive_copy_file`). Copy, clone and duplicate are the same operation. Copies one file by id, with an
  optional new name (else Drive's "Copy of …") and an optional target folder (else the original's folder).
  Folders cannot be copied; Drive's refusal is passed on as a plain message.
- **Move** (`drive_move_file`). Moves one file or folder, by id, into another folder: the file leaves all its
  current folders and gets the new one. Nothing else about the file changes. Moving into the folder it is already
  in is a no-op that succeeds.
- **By id only.** Files and folders are named by their Drive id (as in a Drive link, or `root` for the top of My
  Drive). Names are never matched. An id the account cannot see gets "Google Drive has no file or folder with that
  id, or the connected account cannot see it."
- **Shared drives.** Every call works in shared drives as well as My Drive.
- **Result.** The new file (create, copy) or the moved file: its id, name, type, link (`webViewLink`) and folder
  ids, plus what happened to the index.
- **Index stays consistent.** After a successful write tools0 asks for a Drive sync of the tenant, exactly as the
  Sources page's *Sync now* does. A new or copied file inside a chosen folder then becomes searchable; a file
  moved out of every chosen folder drops out; a file moved in is added. Files outside the chosen folders are not
  indexed (the selection rule of C2 is unchanged). When no folder is chosen, no sync is asked for. A sync that
  cannot start never turns a successful write into an error.
- **Reconnect once.** Tenants connected before SMA-180 hold a read-only grant. Their syncs and answers keep
  working unchanged. Their write calls fail with "Google Drive is connected read-only. An admin must reconnect
  Google on the Sources page to enable Drive writes." Reconnecting (C2, *Connect Google Drive* again) grants the
  full scope and keeps the folder selection. One exception: a move into the folder that is already the file's only
  folder sends no change to Drive, so it succeeds even on a read-only grant.
- **Failures.** Every failure is a tool error with a plain reason, never a partial success. Drive not connected:
  "Google Drive is not connected in tools0. An admin can connect it on tools0's Sources page." A revoked grant:
  the C2 reconnect message. The account may see but not change the file or folder: "The connected Google account
  is not allowed to change that file or folder." Other Drive refusals: "Google Drive did not accept the request:
  <reason>". Setup errors are passed on as they are: "Google Drive setup is incomplete. See the Sources page." and
  "The stored Google sign-in cannot be read with the current TOOLS0_ENCRYPTION_KEY. Reconnect Google Drive on the
  Sources page." A network or other error that is not a Drive refusal: "Google Drive could not be reached. Try
  again." Nothing in a message contains a token or the request URL.
- **Logging.** Each write logs tenant, tool and the affected file id at INFO. Names and text are never logged.

**Acceptance criteria** (each is a test in `./mvnw -q verify`, against the fake Drive unless noted):

- [ ] `tools/list` lists `drive_create_file`, `drive_copy_file` and `drive_move_file`, each with
      `readOnlyHint: false` and `destructiveHint: false`; `drive_copy_file`'s description contains "copy", "clone"
      and "duplicate".
- [ ] An editor's `drive_create_file` with `kind: doc`, a name, a folder id and markdown text returns a new id,
      the name, a link and that folder id; Drive received a Google Doc with `text/markdown` media.
- [ ] `drive_create_file` with `kind` `sheet`, `slides` and `folder` each creates the matching Google type.
- [ ] `drive_create_file` with no folder id creates the file at the top of My Drive (`root`).
- [ ] `drive_copy_file` with a new name and a folder id returns a new id different from the original, the new
      name and the folder id; the original is unchanged.
- [ ] `drive_copy_file` with only a file id returns a copy in the original's folder.
- [ ] `drive_move_file` returns the file with exactly the new folder id as its parent; its id and name are unchanged.
- [ ] After a write in a tenant with a chosen folder, a Drive sync of that tenant was asked for, and a file
      created inside the chosen folder is found by `search_docs` once the sync has run. With no folder chosen, no
      sync is asked for and the result says `not_indexed`.
- [ ] Drive not connected: each write tool returns `isError: true` with the not-connected message.
- [ ] A read-only grant: each write tool returns `isError: true` with the read-only reconnect message; reads
      (`search_docs`, a sync) keep working.
- [ ] Bad arguments return `isError: true` naming the field, and Drive is not called: missing `kind`, `name`,
      `file_id` or `folder_id` (move); an unknown `kind`; `text` with a kind other than `doc`; an unknown
      `text_format`; a name over 250 characters; text over 200,000 characters; an id with characters other than
      letters, digits, `-` and `_`.
- [ ] An unknown file id returns `isError: true` with the "no file or folder with that id" message.
- [ ] A `viewer` identity calling any of the three tools is refused with "You need the editor role for tools0 to
      do that. Ask a Zer0 admin." and Drive is not called; `editor` and `admin` are allowed.
- [ ] The OAuth authorization URL asks for `https://www.googleapis.com/auth/drive` (not `drive.readonly`). A
      grant with either scope can read Drive; only `drive` can write.
- [ ] The real Drive client sends `supportsAllDrives=true` on create, copy, get and update, and maps Google's
      insufficient-scope 403 to the read-only reconnect message (local fake Drive HTTP server).
- [ ] Live (optional, a real test tenant): create a Doc from markdown, copy it, move the copy; Drive shows all
      three with the expected names and folders.

> **Assumed:** Drive's import conversion accepts `text/markdown` media for a new Google Doc. Tests use a fake Drive
> server; only the live check confirms it.
> **Assumed:** a read-only grant is recognised from Google's insufficient-scope 403 on the write call. The granted
> scope is not stored, so there is no migration and the Sources page does not flag tenants that still need to
> reconnect; the write tools' error and the README say it.
> **Assumed:** `text_format` defaults to `plain`; limits are 250 characters for a name and 200,000 for Doc text.
> **Assumed:** when a Drive sync is already running at the time of a write, no second one is queued; the write
> reaches the index at that run if it lists late enough, else at the next scheduled sync (within 15 minutes).

## C14. Workspace delegation: act as the requesting person (SMA-185, Phase 9)

Google Workspace domain-wide delegation lets tools0 act as a person of the tenant's Workspace. Any tenant with Google
Workspace can switch it on itself from the Sources page; nobody creates a key unless they want to.

- **Which service account.** tools0's own, which is **keyless** (the organisation forbids downloadable keys): its email
  and numeric client ID are plain deployment configuration (`TOOLS0_GOOGLE_DELEGATION_SERVICE_ACCOUNT`,
  `TOOLS0_GOOGLE_DELEGATION_CLIENT_ID`). To act as a person, tools0 builds the JWT claims (`iss` = the service account,
  `sub` = the person's email, `scope`, `aud` = Google's token endpoint, `iat`, `exp` under one hour), has Google sign
  them with the IAM Credentials API `signJwt` (authenticated by tools0's own runtime credentials) and exchanges the
  signed JWT for an access token. If signing is refused the message says it is a tools0 server setting the operator must
  fix (Service Account Token Creator role, IAM Credentials API), not something the company can change. A tenant may instead paste a service account key of its own
  (*advanced*, the Gmail flow of C9); a tenant with its own key uses it, else tools0's. Gmail sync (C9) uses the same
  resolution, so existing tenants with their own key are unchanged.
- **Onboarding (Sources page, section *Google Workspace access*).** It shows the service account's client ID and the
  exact comma-separated scope list: `https://www.googleapis.com/auth/drive`, `.../gmail.readonly`,
  `.../admin.directory.user.readonly`. The admin pastes both in Admin console > Security > API controls >
  Domain-wide delegation, types an administrator email and presses *Check access*. tools0 asks Google for a token as
  that email for each scope and shows OK or "not authorised" per scope. The section also says whether Drive writes act
  as the person (and the Drive section repeats it). With no service account at all it says what the operator must set.
- **Verified domains.** *Check access* stores, per tenant, the Workspace domains it proved: the administrator's own
  domain plus the domains of the people the Workspace directory lists (when the directory scope is authorised).
  Rules: the administrator's domain must equal the domain of the email the person is signed in to tools0 with
  (Zer0-verified); a personal Google account (gmail.com, googlemail.com) is refused and never stored; if no scope
  works nothing is stored (earlier domains are cleared). Pressing it again replaces the domains.
- **Only own domains, always.** tools0 acts as an email only when it is on one of that tenant's verified domains
  (and a key is available). Anyone else, and any tenant that has not passed the check, gets the OAuth grant (Drive)
  or is refused (Gmail mailboxes with tools0's key). One tenant's domains never apply to another tenant. With
  tools0's key a Gmail mailbox outside the tenant's verified domains cannot be chosen, and one that is there anyway
  is skipped at sync with a note.
- **Drive writes as the person.** `drive_create_file`, `drive_copy_file`, `drive_move_file` (C13) call Drive with a
  token for `drive` scope, subject = the caller's `email` from the verified Zer0 identity (the identity is passed
  from `/mcp` to the tool). A file shared with the caller but not the connected account can be copied; copies and new
  files are owned by the caller. The OAuth grant is not needed when delegation applies; the index sync still uses it
  (no grant: `index` is `not_indexed`). Background sync keeps its current credential.
- **Errors.** Scope not authorised for `drive`: "Google Drive access as <email> isn't authorised yet. In the Google
  Admin console, open Security > API controls > Domain-wide delegation and add
  https://www.googleapis.com/auth/drive to tools0's service account client." Google rejecting the delegated call
  (401): "Google did not accept tools0's delegated Drive access. Check that ... is added ...". Refusals when acting
  as the person say "you" ("Google Drive has no file or folder with that id, or you cannot see it.", "You are not
  allowed to change that file or folder."). Tokens, keys and Google's error bodies are never shown or logged.

**Acceptance criteria** (tests in `./mvnw -q verify`, fake Drive and fake token endpoint):

- [ ] With delegation set up, the three Drive write tools act as the caller's email; a file shared only with the
      caller can be copied, and the copy and new files are owned by the caller.
- [ ] Without delegation, or for a caller outside the tenant's verified domains, or a tenant with a key but no
      verified domain, the tools act as the OAuth grant and no token is requested.
- [ ] Delegation without any Drive grant works; with neither, the not-connected message.
- [ ] An unapproved `drive` scope gives the message naming the scope to add.
- [ ] The Sources page shows tools0's client ID, the exact comma-separated scope list and the administrator email
      field; *Check access* shows OK or not authorised per scope and stores the verified domains; the Drive section
      says whether delegation is active.
- [ ] *Check access* refuses an administrator on another domain than the signed-in person, a personal account and a
      malformed email, without calling Google.
- [ ] Tenant A's configuration can never act as a tenant B email (Drive), and a Gmail mailbox of tenant B's domain
      cannot be chosen or synced by tenant A.
- [ ] A tenant's own pasted key wins over tools0's; with tools0's key, Gmail sync works for mailboxes on verified
      domains.
- [ ] With tools0's keyless account, the claims sent to `signJwt` name the service account, the person and the scope,
      expire within an hour, and the signed JWT is exchanged at the token endpoint (local fake servers); a refused
      `signJwt` gives the operator-setup message and no per-scope rows; the runtime's token is sent as the bearer.
- [ ] No key, token or Google error body appears on any page, message or log.

> **Assumed:** only the administrator's domain and the directory's user domains are claimed, because Google offers no
> scope-free way to list a customer's domains; the same-domain rule on the signed-in person prevents claiming another
> company's domain, and Google refuses tokens for domains whose admin has not authorised the client.
> **Assumed:** delegation needs a passed *Check access* even for tenants with their own key; until then Drive keeps
> using the OAuth grant, so nothing changes silently for existing tenants.

## C15. Save Gmail attachments to Drive (SMA-186, Phase 10)

People ask Zer0 to put a file they received by email into a Drive folder. An email attachment is not a Drive file, so
`drive_copy_file` cannot do it. Two MCP tools do (arguments in spec/mcp.md). Both act only on the **asking person's
own mailbox**: the mailbox is their verified Zer0 `email`, never an argument.

- **Who may.** Reading needs Workspace delegation for that email (C14): the tenant has tools0's service account (with
  a verified domain containing the email) or its own pasted key. Without it: "tools0 can't read your Gmail yet. An
  admin can set up Google Workspace access on tools0's Sources page." An email outside the verified domains (tools0's
  key): "tools0 can only read the Gmail of people on this company's verified Google Workspace domain, and your email
  isn't on one." No email sent: "tools0 needs your email to read your Gmail, and none was sent." Needs no mailbox
  to be chosen for indexing (C9); this is on-demand and nothing read is stored in tools0.
- **Find** (`gmail_list_attachments`, viewer, read-only). By `message_id`, or by a Gmail search `query` (tools0 adds
  `has:attachment`; up to 10 messages, only those with attachments). Each attachment: id, file name, media type, size.
- **Save** (`gmail_save_attachment_to_drive`, editor). Takes the message id, either the attachment id or its file
  name, a target `folder_id`, an optional new `name`, and optional `convert`. Gmail's attachment ids can change between
  reads, so the message is read again and the attachment is matched by id, else by file name (case-insensitive; two
  with the same name need the id). The attachment is downloaded (`users.messages.attachments.get`, scope
  `gmail.readonly`, as the caller) and uploaded with Drive `files.create` as a resumable upload (`uploadType=resumable`: metadata, then the session URI, then the bytes; `supportsAllDrives=true`) as the
  caller when C14 applies to them, else as the connected Google account (not connected: the Drive not-connected
  message). The result is the new file's id, name, type, link and folder, plus `index`, as for the Drive tools.
- **Convert.** `convert: true` asks Drive to turn Word (doc, docx, odt, rtf, txt), Excel (xls, xlsx, ods, csv) and
  PowerPoint (ppt, pptx, odp) files into a Google Doc, Sheet or Slides; the name loses its extension unless a name was
  given. Any other file with `convert: true` is refused before download. Default: the original format.
- **Size limit.** 25 MB. Over it (by Gmail's reported size, or after download): "<file> is 26.0 MB; tools0 saves
  attachments up to 25 MB. Download it from Gmail and upload it to Drive yourself." Nothing is uploaded.
- **Failures.** Unknown message in the caller's mailbox: "Gmail has no message with that id in your mailbox." (also
  for another person's message id). No matching attachment: the message's attachment names are listed. Google's
  refusals use the Gmail delegation messages of C9. Keys, tokens and Google error bodies are never shown or logged;
  attachment contents and file names are never logged.

**Acceptance criteria** (tests in `./mvnw -q verify`, against fakes; the real HTTP clients against local servers):

- [ ] `tools/list` has `gmail_list_attachments` (read-only) and `gmail_save_attachment_to_drive` (not read-only, not
      destructive); a viewer may list but not save.
- [ ] Listing by message id and by query shows each attachment's id, name, type and size; only the caller's mailbox
      is ever queried, whatever else is passed; another person's message id is "not found".
- [ ] Saving uploads the attachment's bytes to the folder as the caller and returns id, name, link and folder; a
      new name and a file name instead of an id work; a stale id falls back to the file name.
- [ ] `convert: true` makes a Google Doc or Sheet from docx or xlsx; default keeps the original; a PDF with convert
      is refused without downloading.
- [ ] Over 25 MB (reported or actual) is refused with the size message and nothing is uploaded.
- [ ] A tenant with its own key and no delegation reads as the caller and uploads with the OAuth grant; with neither
      delegation nor a Drive grant the not-connected message is returned before any download.
- [ ] A caller outside the verified domain, or a tenant with no Workspace access, cannot read any mailbox.
- [ ] The real Gmail client lists messages, finds attachments in nested parts, downloads base64url data and caps size;
      the real Drive client uploads through a resumable session (session URI, then chunked PUTs, including a body over 5 MB) with optional conversion (local fake servers).

> **Assumed:** Drive's resumable upload and import conversion work as documented for files up to 25 MB; only a live
> check confirms them. **Assumed:** Drive's import conversion handles the media types above; the live check confirms it.
> **Assumed:** a message with an attachment that has no `attachmentId` (inline body data) is not listed.

