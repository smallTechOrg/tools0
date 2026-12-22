# tools0

Connects the tools a company uses (Google Drive, Gmail, Linear, Trello, Grain, Figma, Slack history, ...) and makes
their data and actions available to the Zer0 agents over MCP (`/mcp`, see `spec/mcp.md`). People talk to
**Zer0** in Slack; Zer0 calls tools0 to answer from the company's own content with source links and quoted
snippets. (Formerly **docs0**, renamed on 2026-12-01; tokens issued as `d0-mcp-…` keep working.)

tools0 does not use vector search or embeddings. Claude searches a keyword index, opens
whole documents, and answers only from what it read. Every quote in an answer is checked
against the source document before it is shown.

**Status:** all phases are built (0 scaffold, 1 Drive answers, 2 feedback and corrections, 3 Linear and Trello,
4 Grain, Slack history and audience-aware access, 5 Gmail, 6 repeat-question answers, stale flags and Insights,
7 multi-company onboarding). It answers from Google Drive, Linear, Trello, Grain, Figma, Slack history and Gmail
(each mailbox private to its owner), can file a Linear issue when asked (after the
asker confirms; Trello cards go through Zer0, which lends tools0 Trello per call), answers repeat questions in channels you opt in, flags answers that lean on old
documents, and reports what people ask (Insights, weekly digest). See [spec/roadmap.md](spec/roadmap.md).
The tests use fakes for every network edge, so these need real credentials to verify: Slack (events, scopes,
`conversations.info` replies, Add to Slack), Anthropic, Google Drive and Gmail
(domain-wide delegation), Linear, Trello, Grain and Figma (Figma has no live check yet; its client is tested only
against a local fake Figma server). The live checks under `src/test/java/com/tools0/live` do that.

## What you need

- Java 25
- PostgreSQL 14 or newer, running locally, with a database named `tools0`
  (`createdb tools0`; tests use `tools0_test`)
- An Anthropic API key
- A Slack workspace where you can create an app
- A Google account that can open the Drive folders you want indexed, and a Google Cloud
  project where you can create an OAuth client
- Optional: a Linear workspace (step 4), and Trello connected in Zer0 (step 5)

## Setup

Copy `.env.example` to `.env` and fill it in as you go. `.env` is git-ignored.

### 1. Anthropic

Set `TOOLS0_ANTHROPIC_API_KEY`. The default model is `claude-sonnet-5-5`.
`TOOLS0_MONTHLY_BUDGET_USD` is a hard monthly cap: tools0 stops answering once the logged
cost of the month's answers reaches it.

**Another model, switched on the fly.** The **Model** admin page (single-company deployments only, since it applies to every company) switches the whole
deployment to any OpenAI-compatible Chat Completions endpoint (OpenAI, OpenRouter, Groq, Together, Ollama,
vLLM, LiteLLM, ...): base URL, model, API key (stored encrypted, so `TOOLS0_ENCRYPTION_KEY` must be set) and
prices per million tokens for the budget. **Test the endpoint without saving** makes one small tool call
first; the model must support tool (function) calling. Every process, the Cloud Run jobs included, picks a
change up within 15 seconds, with no redeploy. Choosing Anthropic again goes back to the key above.

**Model set by the deployment.** Set `TOOLS0_LLM_BASE_URL`, `TOOLS0_LLM_MODEL` and `TOOLS0_LLM_API_KEY` (all three) to
use an OpenAI-compatible endpoint for the whole deployment, service and jobs alike, from configuration instead of the
Model page. It then outranks anything saved on the Model page, which shows the endpoint and model read-only with a
note that the deployment sets them (and refuses to save). `TOOLS0_LLM_INPUT_PRICE` and `TOOLS0_LLM_OUTPUT_PRICE` (USD
per million tokens) feed the monthly budget; they default to the Anthropic prices, which is right when the gateway
serves the same Claude model. Leave any of the three unset and the Model page decides as before (tools0 logs a warning
when only some are set). Production uses router0, smallTech's LLM gateway: `TOOLS0_LLM_BASE_URL=https://api.router0.smalltech.in/v1`,
`TOOLS0_LLM_MODEL=claude-sonnet-5-5`, the key in Secret Manager as `tools0-router0-api-key`.

**Checking the model end to end.** `--tools0.job=model-check` makes one tiny tool call through whichever model is in use
(the same routing as answers) and records it in the usage log (purpose `model_check`, on the Costs page). Hosted, run
it as a one-off execution of the sync job: `gcloud run jobs execute tools0-sync --region us-central1 --project
ai-agent-boilerplate0 --args=--tools0.job=model-check --wait`; it exits non-zero when the model does not answer.

### 2. Slack app

1. Go to <https://api.slack.com/apps> → **Create New App** → **From a manifest**, pick
   your workspace, and paste [slack/manifest.yml](slack/manifest.yml).
2. **Install to Workspace**. Copy the **Bot User OAuth Token** (`xoxb-…`) from
   *OAuth & Permissions* into `TOOLS0_SLACK_BOT_TOKEN`.
3. Under *Basic Information → App-Level Tokens*, generate a token with the
   `connections:write` scope. Copy it (`xapp-…`) into `TOOLS0_SLACK_APP_TOKEN`.
4. Invite the bot to the channels where the team will use it: `/invite @tools0`.

If you created the app before feedback existed, paste the manifest again (*App Manifest*
in the app settings) so the app also subscribes to `reaction_removed`, `app_uninstalled` and `tokens_revoked`.
The manifest no longer asks for the `im:read` scope (tools0 knows a direct message from the event itself), so an
app that still has it can keep it or drop it.

tools0 connects out to Slack over Socket Mode, so it needs no public URL. (To serve several companies instead,
see [Running tools0 for several companies](#running-tools0-for-several-companies).)

### 3. Google Drive

You connect Drive by signing in with Google on tools0's Sources page. That needs a Google
OAuth client, created once:

1. In [Google Cloud Console](https://console.cloud.google.com), create or pick a project.
   Under **APIs & Services → Library**, enable the **Google Drive API**.
2. Under **APIs & Services → OAuth consent screen**, set the app up with user type
   **Internal** (for a Google Workspace organisation, this limits sign-in to your own
   people and needs no review by Google).
3. Under **APIs & Services → Credentials → Create credentials → OAuth client ID**, choose
   **Web application** and add this **Authorized redirect URI**:
   `http://localhost:8080/admin/sources/google/callback`
4. Put three values in `.env`:
   - `TOOLS0_GOOGLE_OAUTH_CLIENT_ID` — the client ID
   - `TOOLS0_GOOGLE_OAUTH_CLIENT_SECRET` — the client secret
   - `TOOLS0_ENCRYPTION_KEY` — a key of your own, made with `openssl rand -base64 32`.
     tools0 encrypts the stored Google sign-in with it. To change it later without reconnecting
     anything, put the old key in `TOOLS0_ENCRYPTION_KEY_PREVIOUS` (see "Rotating `TOOLS0_ENCRYPTION_KEY`").
5. Start tools0 (see [Run](#run)) and open <http://localhost:8080/admin/sources>. Click
   **Connect Google Drive** and sign in. Pick the folders to index from My Drive, Shared
   with me or your shared drives, then click **Sync now**.

tools0 asks Google for the full Drive scope (`https://www.googleapis.com/auth/drive`) so that Zer0 can create, copy
and move files through the MCP Drive tools (`drive_create_file`, `drive_copy_file`, `drive_move_file`; editors
and admins only). Syncing only reads, and tools0 never edits, renames, deletes or re-shares an existing file. It
indexes only the folders you pick, including everything inside them. Nothing is indexed until you pick a folder.
You can change the folders, reconnect or disconnect on the same page at any time.

**Reconnect once for Drive writes.** A company that connected Drive before this change holds a read-only grant
(`drive.readonly`). Its syncs and answers keep working, but the Drive write tools answer "Google Drive is connected
read-only. An admin must reconnect Google on the Sources page to enable Drive writes." An admin clicks **Connect
Google Drive** again on the Sources page once; the folder selection is kept.

Indexed types: Google Docs, Sheets and Slides, PDFs, and plain text, Markdown and CSV
files. tools0 syncs at startup and every 15 minutes.

The Sources page is an admin page. Admin pages need "Sign in with Google" via Zer0 (see
"Zer0 identity" below): set the three `TOOLS0_ZER0_*` settings, also on your laptop. If tools0 is not at
`http://localhost:8080`, set `TOOLS0_PUBLIC_URL` to its address, register
`<TOOLS0_PUBLIC_URL>/admin/sources/google/callback` as the redirect URI, and open the
Sources page at that same address.

### 4. Linear (optional)

Linear needs no OAuth client and no new environment variable, only the `TOOLS0_ENCRYPTION_KEY`
from step 3. You paste a personal API key on the Sources page and tools0 stores it encrypted.

1. In Linear open **Settings → Account → Security & access** and, under **Personal API
   keys**, create a key. Copy it (it starts with `lin_api_`). The key can do what you can do
   in Linear, so use the account of someone who can see the teams you want indexed and who is
   allowed to create and change issues. Zer0 uses the same key to look up, update (state,
   assignee, priority, labels to add, due date) and comment on issues through the MCP tools
   `linear_get_issue`, `linear_update_issue` and `linear_comment`; changes and comments show as
   made by this account.
2. Open <http://localhost:8080/admin/sources>, find **Linear**, paste the key and click
   **Connect Linear**. tools0 tests the key with one call and stores it only if Linear accepts
   it. The page then shows the workspace name; the key is never shown again.
3. Tick the **teams** to include and click **Save**. Nothing is indexed until a team is
   ticked. **Check access** shows how many issues tools0 can read per team; **Sync now**
   starts a sync (otherwise it runs at startup and every 15 minutes).

Indexed: every non-archived issue of the chosen teams (status, assignee, labels, priority,
due date, project, cycle, description and the first 50 comments), the projects of those teams
and the Linear documents attached to those projects. **Disconnect** deletes the stored key and
removes Linear items from answers.

### 5. Trello (optional, borrowed from Zer0, SMA-219)

tools0 keeps no Trello key or token. Zer0 holds the company's Trello connection and lends tools0 the API key and a
token per call, the same way as GitHub below: an MCP tool trades the person's `X-Zer0-Identity` at Zer0's token
endpoint (audience `trello`, scope `trello:read` for `trello_list_boards` and `trello_get_card`, `trello:write` for
`trello_create_card`, `trello_update_card` and `trello_comment`); the background sync and the Sources page borrow
with the Zer0 tenant as the subject (`trello:read` only). The Zer0 tenant is the tools0 tenant's slug, or the
`TOOLS0_ZER0_TENANT_MAP` entry that maps to it. A loan is kept in memory only, until shortly before Zer0 says it
expires, and is never stored or logged.

1. In Zer0, connect Trello at `/admin/t/<tenant>/connections`.
2. In Zer0, enable the agent link **tools0 → trello** with the scopes `trello:read` and `trello:write`.
3. On tools0's Sources page, the **Trello** section says "Trello comes from Zer0" and shows the Trello account
   Zer0 is connected as, or Zer0's reason for refusing. Tick the **boards** to include and **Save**, then
   **Sync now**. There is nothing to paste and no Disconnect here: to stop indexing, untick every board.

If Trello stops accepting Zer0's connection, tools and syncs answer "Trello refused Zer0's connection. Ask a Zer0
admin to reconnect Trello in Zer0." and nothing indexed is deleted. Updates and comments show as made by the
account Zer0 connected. Trello shows members' emails only in some cases, so `members_add` finds a person by the
email Trello shows, else by Trello's member search on the card's board. A Trello key and token stored by an
earlier tools0 are deleted by migration `V13__delete_trello_credential.sql` (the Trello source and its chosen boards
stay). Who may write to Trello (`trello:write`, Zer0's editor role) is decided by Zer0, not by tools0.

Indexed: for each chosen board a document with its description and its lists with card
counts, and one document per open card (list, labels, members, due date, description,
checklists with ✓ and ☐ items, and comments). tools0 stays under Trello's rate limit and backs
off when Trello asks it to.

### GitHub (borrowed from Zer0, SMA-202)

tools0 keeps no GitHub key. Zer0 holds the organisation's GitHub connection (its GitHub App) and lends tools0 a
short-lived token per call: tools0 trades the person's `X-Zer0-Identity` at Zer0's token endpoint (audience
`github`, scope `github:read` for reads, `github:write` for writes). Zer0 checks the person's role and the agent
link every time, so nothing is set up here. To turn it on, in Zer0: connect GitHub at
`/admin/t/<tenant>/connections`, then enable the agent link **tools0 → github** with the scopes to allow.

MCP tools: `github_search` (issues and pull requests in the organisation), `github_get` (a pull request with
reviewers, latest reviews and checks; an issue; or a file, by link), `github_list_prs` (open pull requests by
repository, author or requested reviewer), `github_comment` and `github_create_issue` (editor role; posted by
Zer0's GitHub app with the asker's name). Only repositories of the connected organisation are used.
`TOOLS0_GITHUB_API_URL` (default `https://api.github.com`) exists for tests.

### Grain (optional)

Grain needs no OAuth client, only the `TOOLS0_ENCRYPTION_KEY` from step 3. tools0 reads your
meeting recordings (AI summary, notes, highlights and transcript) and never changes anything in
Grain.

1. In Grain open **Settings → Integrations → Public API** (<https://grain.com/app/settings/integrations?tab=api>).
   A workspace admin can create a **workspace access token**, which sees every recording in the
   workspace (not on every plan). Anyone can create a **personal access token** from their account
   integrations page; it sees only that person's recordings. Copy the token.
2. Open <http://localhost:8080/admin/sources>, find **Grain**, paste the token and click
   **Connect Grain**. tools0 tests it with one call and stores it only if Grain accepts it. The
   page then shows the account name; the token is never shown again.
3. **Check access** shows how many recordings tools0 can read; **Sync now** starts a sync
   (otherwise it runs at startup and every 15 minutes).

Only recordings from the last 365 days are indexed. Change that with `TOOLS0_GRAIN_HISTORY_DAYS`
in `.env`; recordings that fall out of the window are removed from answers at the next sync.
Each recording is one document: date, duration, participants, summary and notes, then the
transcript with a time and speaker per line. A recording whose transcript is not ready yet is
indexed with what exists and refreshed at the next syncs. **Disconnect** deletes the stored token
and removes Grain recordings from answers.

### Figma (optional)

Figma needs no OAuth client, only the `TOOLS0_ENCRYPTION_KEY` from step 3. tools0 reads the files of the Figma
projects you choose and never changes anything in Figma.

**Who sees it.** Like the Drive folders you choose, the Figma projects you choose are **shared team knowledge**:
anyone who asks tools0, in any channel, can get an answer from them. tools0 does not copy Figma's per-file sharing,
so only tick projects the whole team may see.

1. In Figma open **Settings → Security → Personal access tokens** and choose **Generate new token**. Give it
   read-only access to **current user**, **file content**, **file versions**, **comments** and **projects**. Use
   the account of someone who is a member of the teams you want indexed. Copy the token (it starts with `figd_`).
   Figma tokens expire: when one does, the Sources page and the status page say "Figma rejected the access token";
   make a new one and connect again.
2. Open <http://localhost:8080/admin/sources>, find **Figma**, paste the token and click **Connect Figma**. tools0
   tests it with one call and stores it only if Figma accepts it. The page then shows the account; the token is
   never shown again.
3. Figma cannot tell tools0 which teams you are in, so **add each team by its id**: open the team in Figma and copy
   the number after `/team/` in the address bar, or paste the whole link, and click **Add team**.
4. Tick the **projects** to include, or "Every project of <team>, new ones too", and **Save**. Nothing is indexed
   until something is ticked. **Check access** shows how many files tools0 can read per project; **Sync now** starts
   a sync (otherwise it runs at startup and every 15 minutes).

Indexed, per file: a document with the file's name, project, team, when it was last changed and by whom, its
pages and their top-level frames, each with its own link and the text on it; and, when the file has comments, a
second document "Comments: <file>" with every comment's author, date and text, whether it is open or resolved, the
frame it is pinned to, and its replies. Links open the file in Figma, or the exact page or frame. A file is read
again only when it changed; comments of unchanged files are refreshed once a day. At most
`TOOLS0_FIGMA_MAX_CHARS` characters of text are indexed per file (default 100,000); a longer file is cut and the
document says so. tools0 stays within Figma's rate limits by waiting when Figma asks it to, and stops for that run
when Figma asks for a long pause. **Disconnect** deletes the stored token and removes Figma files from answers.

### Slack history and private channels

tools0 can also learn from what your team says in Slack, so it can answer "what did we decide
about X?" from a channel discussion. Open **Sources → Slack history**, tick the channels to
include and press **Save**, then **Sync now**. Nothing is indexed until you tick at least one.

**What is indexed.** Only the channels you tick: one document per thread, and one document per
channel per day for messages that are not in a thread, for the last `TOOLS0_SLACK_HISTORY_DAYS`
days (default 180). Joins, leaves, topic changes and tools0's own messages are left out. Edited
messages are re-read and deleted messages disappear at the next sync. A channel you untick (or
that tools0 can no longer see) has its documents removed at the next sync.

**What is never indexed.** Direct messages and group direct messages. tools0 does not read them
at all: it only ever asks Slack for the channels you ticked.

**How private channels are protected.** Public channels are shared knowledge. A private channel
can be ticked once tools0 has been invited to it (`/invite @tools0` in that channel), and its
messages are then **restricted**: tools0 only uses them in an answer when *everyone who will see
that answer* is a member of that private channel. Restricted documents are used only in direct messages
(the one person) and in private channels (every member of that channel); a **public channel** can be read by
anyone in the workspace, so it only ever gets shared knowledge, and so does any channel whose privacy Slack
cannot tell tools0 (tools0 asks Slack with `conversations.info`, which the existing `channels:read`,
`groups:read` and `mpim:read` scopes cover, and remembers the answer for a few minutes). If even one person is
outside the private channel, the messages are invisible to the answer: not quoted, not cited,
not even hinted at. Bots and deactivated users are not counted as people. Membership is
re-read on every sync, so someone who leaves a private channel stops being covered at the next
sync. If tools0 cannot tell who is in the channel it hides that channel's documents until it can.

**One-time step for the new permissions.** Slack history needs two new bot scopes,
`users:read.email` (to match people by email as well as by Slack id) and `channels:join` (to
join public channels you tick). If you created the app earlier:

1. Open your app at <https://api.slack.com/apps> → **App Manifest**, paste the current
   [slack/manifest.yml](slack/manifest.yml) and save.
2. **Reinstall the app** (*Install App → Reinstall to Workspace*). The bot token stays the same.

Until then Slack history still works for public channels and matches people by Slack id; the
Sources page shows a note that emails cannot be read. For each private channel, run
`/invite @tools0` in it; the Sources page shows "invite @tools0 to #name" while tools0 is not in
it.

### Google Workspace access (optional, recommended)

With this, tools0 acts **as the person asking** instead of as one connected account: a Drive file shared only with
them can be copied, and what they create is theirs. Gmail can also be read without each company making a key.
Three MCP tools work **only** with this set up, because they must never fall back to the connected account:
`open_google_file` (read a Doc, Sheet, Slides file, PDF or other text file by its link), `drive_list_folder` (what is
directly inside a folder) and `comment_google_doc` (add a comment as the person). They need no scope beyond the
`drive` scope below; a Sheet is read through a Drive export, so the Sheets API is not needed.

**Operator, once per deployment.** tools0's service account has **no key** (the organisation forbids creating them).
In Google Cloud make a service account (for example `tools0-workspace`) with no project roles, and give tools0's runtime
service account (`tools0-run` on Cloud Run) the **Service Account Token Creator** role
(`roles/iam.serviceAccountTokenCreator`) on it. Enable the **IAM Credentials**, **Admin SDK**, **Google Drive** and
**Gmail** APIs in the project. Then set two plain environment variables (not secrets):
`TOOLS0_GOOGLE_DELEGATION_SERVICE_ACCOUNT` (its email) and `TOOLS0_GOOGLE_DELEGATION_CLIENT_ID` (its numeric unique ID,
the Client ID companies authorise). tools0 signs a JWT as it through the IAM Credentials API (`signJwt`) with its runtime
credentials and exchanges it for a token that acts as the person. Locally there are no such credentials: use a key of your
own under Gmail instead. If signing is refused the Sources page says it is a tools0 server setting.

**Each company's Google Workspace admin, on the Sources page** (section *Google Workspace access*): open
*Admin console → Security → API controls → Domain-wide delegation → Add new*, paste the **client ID** shown on the page
and these scopes (the page shows them ready to copy):
`https://www.googleapis.com/auth/drive,https://www.googleapis.com/auth/gmail.readonly,https://www.googleapis.com/auth/admin.directory.user.readonly`.
Then type your administrator email (same domain as the email you sign in to tools0 with) and press **Check access**:
tools0 tests each scope and shows OK or *not authorised* per scope, and records your Workspace domains. tools0 only
ever acts as people on those domains. A company that prefers its own service account can still paste a key under
Gmail; if it does, that key is used instead of tools0's.

### Gmail (optional)

tools0 can answer from your email, **with every mailbox private to its owner**. A Google Workspace
administrator connects everyone once (domain-wide delegation); tools0 indexes the mailboxes you choose.
A person's mail can appear in an answer only when everyone who will see that answer is entitled to it,
which in practice means **in that person's own direct message with tools0**. It is never used in a
channel, in a group chat or in anyone else's DM. Beyond the mailbox owner, you can list extra people
per mailbox ("also visible to") for a shared inbox such as support@: the mailbox's mail is then also
available in their DMs. **tools0 can read every mailbox you add**; it only ever reads (the Gmail
scope is `gmail.readonly`) and never sends, changes or deletes anything.

**What is indexed.** For each chosen mailbox, one document per conversation thread from the last
`TOOLS0_GMAIL_HISTORY_DAYS` days (default 90): subject, then each message with From, To, Cc and Date
and its text (plain text preferred, HTML turned into text, quoted replies and short signatures
trimmed). Attachment file names are listed; attachments are never downloaded. **Left out:** Spam, Trash,
Drafts, and the Promotions, Social and Forums categories. A thread that is deleted, trashed, or older
than the window is removed at the next sync; tools0 re-reads a thread only when Gmail says it changed.

**Admin steps** (you must be a Workspace administrator; the Sources page repeats these):

1. In [Google Cloud Console](https://console.cloud.google.com/) make or pick a project and enable the
   **Gmail API** (**APIs & Services → Library**). If you want to pick people from your directory, also
   enable the **Admin SDK API**.
2. **IAM & Admin → Service Accounts → Create service account** (no roles needed). Open it, then
   **Keys → Add key → Create new key → JSON**. A file downloads.
3. Open **Sources → Gmail**, paste the whole contents of that file and press **Save key**. tools0
   checks it and stores it encrypted (it needs `TOOLS0_ENCRYPTION_KEY`, like the other tools). The key
   is never shown again: the page shows only the service account's email and its **client ID**.
4. In the [Admin console](https://admin.google.com/ac/owl/domainwidedelegation) go to **Security →
   Access and data control → API controls → Domain-wide delegation → Add new**. Paste the client ID
   from the Sources page and the scope `https://www.googleapis.com/auth/gmail.readonly`. Only if you
   want the directory import, add `https://www.googleapis.com/auth/admin.directory.user.readonly`
   too (comma separated). Press **Authorise**.
5. Back on **Sources → Gmail**, choose the mailboxes: type email addresses, one per line, or give the
   email of an administrator and press **Load people from Google Workspace** and tick the people to
   include. Press **Save**. Optionally fill **Also visible to** for a shared inbox. Nothing is indexed
   until at least one mailbox is chosen.
6. Press **Check access**: each mailbox gets a ✓ with its message count, or the reason in plain words
   (delegation not authorised, Gmail API not enabled, person not found or suspended). Then **Sync now**.

Removing a mailbox or a viewer takes effect at the next sync (every few minutes, or **Sync now**).
**Disconnect** deletes the key and removes all mail from answers. Setting a wrong or revoked key fails
the run with a clear message and deletes nothing; a mailbox that cannot be read is skipped, shown with
its reason, and the others carry on.

**One thing people must know: Gmail matches a person to their Slack account by email, so the Slack
app needs the `users:read.email` scope (added in the Slack history step above) and people's Slack
email must be the same as their Gmail address.** Without it, or when someone's Slack email is hidden or
different, their mail is simply not shown to them (tools0 errs on the side of hiding).

**Admin pages never show private answers.** An answer that used a private source (a mailbox or a
private channel) is not shown on the Corrections page ("Unhappy answers", or the original answer of a
pending correction) or the Costs page: those show "This answer used a private source, so it isn't shown
here." instead of its text, sources and quotes.

### Creating issues and cards

tools0's Slack answers read from Linear and Trello and never edit or delete anything there. The one thing
they write is a **new** Linear issue, and only like this:

1. Someone asks in a thread, for example "@tools0 file a Linear issue for the Safari login bug,
   high priority". tools0 only drafts when it is asked in the conversation; it never files on
   its own.
2. tools0 answers with what it drafted, and posts the **draft** in the thread: kind, where it
   will go (Linear team, or Trello board and list), title and description, with **Create** and
   **Cancel** buttons. Nothing exists in Linear or Trello yet.
3. Only the person who asked can click. **Create** makes the item once (a double click makes
   one) and replaces the draft with a link to it. **Cancel** drops it. A draft not confirmed
   within an hour expires.

The tools to draft are offered to the model only when Linear is connected and has a team
chosen. If a create fails, tools0 says so and records the error; it does not retry.

Trello cards are not drafted from Slack any more (SMA-219): Trello is borrowed from Zer0, and a write needs the
person's Zer0 identity, which a Slack click does not carry. Asked for a card, tools0 says to ask Zer0; a Trello
draft left from before fails with that message and creates nothing.

### Repeat-question answers, stale documents and Insights (Phase 6)

Everything here is off or silent until you turn it on, and none of it needs a new key. The new
settings are optional:

| Variable | Default | What it does |
| --- | --- | --- |
| `TOOLS0_PROACTIVE_MAX_PER_HOUR` | `3` | Most unprompted answers per opted-in channel per hour. |
| `TOOLS0_STALE_DAYS` | `365` | An answer that cites a document last updated longer ago than this says it may be out of date. |
| `TOOLS0_DIGEST_CRON` | `0 0 9 * * MON` | When the weekly digest is posted (Spring cron: second minute hour day month weekday). `-` turns the schedule off. |
| `TOOLS0_TIMEZONE` | `UTC` | Time zone of that schedule, for example `Europe/London`. |

**One-time step if you created the Slack app before Phase 6.** Asking a document's owner to review
it opens a direct message with them, which needs the `im:write` bot scope (added to
[slack/manifest.yml](slack/manifest.yml)). Paste the current manifest again (*App Manifest* in the
app settings, save) and **reinstall the app** (*Install App → Reinstall to Workspace*); the bot token
stays the same. Until then everything else works and only the "Ask the owner to review" button says
that Slack did not accept the message.

## Run

```
./mvnw spring-boot:run
```

Open <http://localhost:8080> for the status page: connection state for the Database, Slack, Anthropic,
Google Drive, Gmail, Linear, Trello, Grain, Figma and Slack history, the document count, the last sync and this month's spend, with a link to the
Sources page. The status page and the admin pages need an admin signed in through Zer0 (there is no password and no
"this machine" shortcut); without the Zer0 settings nobody can sign in. `/health` returns the same as JSON, open to
anyone; in hosted mode (an https `TOOLS0_PUBLIC_URL`, multi-tenant, or Slack over HTTP) it returns only
`{"status":"UP"}`, and hosted mode refuses to start without the Zer0 settings. Otherwise the app starts even when a
credential is missing; the status page says what is not set up.

### Multiple companies

tools0's data is organised per company (tenant), and the code no longer assumes there is only one: admin pages,
Slack events and scheduled jobs each work for an explicitly named company, and a second company's documents,
corrections, spend and Slack workspace can never reach the first. **The pilot setup above is unchanged**: one
tenant created from `TOOLS0_TENANT_SLUG`/`TOOLS0_TENANT_NAME`, one admin password, Slack over Socket Mode with the
tokens from `.env`. At startup tools0 registers that Slack workspace for the tenant (it stores the bot token
encrypted, so `TOOLS0_ENCRYPTION_KEY` must be set). Leave the three `TOOLS0_SLACK_CLIENT_*`/`SIGNING_SECRET`
settings blank and nothing below applies.

### Running tools0 for several companies

Socket Mode is for a single-company pilot. To let other companies add tools0 to their own Slack and manage their
own docs, run it as a distributed Slack app:

1. **Create the Slack app** from [slack/manifest-distributed.yml](slack/manifest-distributed.yml) (replace
   `YOUR-DOMAIN` with your host first). It has the same scopes and events as the pilot manifest, but Slack calls
   tools0 over HTTPS (`/slack/events`, `/slack/interactions`) instead of Socket Mode. Under *Manage Distribution*
   activate public distribution. Admins do not sign in with Slack: they use Google via Zer0.
2. **Set three settings** from *Basic Information → App Credentials*: `TOOLS0_SLACK_CLIENT_ID`,
   `TOOLS0_SLACK_CLIENT_SECRET` and `TOOLS0_SLACK_SIGNING_SECRET`. With all three set, tools0 is in multi-tenant mode.
   Also set `TOOLS0_ENCRYPTION_KEY` (bot tokens are stored encrypted) and the Zer0 settings (multi-tenant mode
   refuses to start without them).
3. **Use a public https URL.** `TOOLS0_PUBLIC_URL` must be the public `https://` address Slack reaches (a reverse
   proxy with TLS in front of tools0 is fine). tools0 logs a warning at startup when it is not https. Admin session
   cookies are `HttpOnly`, `SameSite=Lax` and `Secure` when the URL is https.
4. **What happens on install.** The landing page (`/`) has an **Add to Slack** button. When a workspace installs
   tools0, a company is created for it (its name is made URL-safe and unique, for example `acme`, `acme-2`), the bot
   token is stored encrypted, and the installer gets a welcome message with a link to the Start page. (Who may
   administer the company is decided in Zer0.) Installing again renews the token and keeps
   the company's data; a suspended company stays suspended. If a workspace removes tools0 (Slack's `app_uninstalled`
   or `tokens_revoked` events, which the app must be subscribed to), tools0 stops serving it but keeps its data.
5. **Signing in.** Admins click **Sign in** (`/admin/login`) and use **Sign in with Google** via Zer0. They enter
   the company whose Zer0 tenant they signed in for, and only with the tools0 role `admin` there. The **Start** page
   (`/admin/start`) is a checklist for the company (Slack connected, add knowledge, invite tools0 to channels, try
   it). A session ends after 8 hours idle or 12 hours after sign-in; a role removed in Zer0 takes effect at the next
   sign-in. Install and sign-in pages allow 30 requests a minute per address. In this mode nobody can change the
   Model page (it applies to every company); change it in a single-company deployment or in the database.
6. **Budget per company.** A company that installs itself starts with its own cap of `TOOLS0_NEW_TENANT_BUDGET_USD`
   (default 5 USD a month, so a new install is never unmetered); the pilot company, created from
   `TOOLS0_TENANT_SLUG`, uses the global `TOOLS0_MONTHLY_BUDGET_USD`. A company's own cap in the database wins:
   `NULL` means "use `TOOLS0_MONTHLY_BUDGET_USD`", any number is the cap in USD, and **`0` means no budget at all,
   every question is refused**. The operator raises a company's cap in the database:
   `UPDATE tenant SET monthly_budget_usd = 25 WHERE slug = 'acme';` (`NULL` goes back to the default). To suspend a company: `UPDATE tenant SET status = 'SUSPENDED' WHERE slug = ...`
   (its admins can still sign in but only see a "suspended" page; set `'ACTIVE'` to lift it).
7. **Google Drive caveat.** All companies connect Google Drive through the one Google OAuth client you configured
   (`TOOLS0_GOOGLE_OAUTH_CLIENT_ID`). For other companies' admins to sign in with it, that client must be set up as
   an **External** app and pass Google's OAuth verification (the `drive` scope is a restricted scope). With an
   **Internal** client only people in your own Google Workspace domain can connect Drive. Linear, Grain and
   Figma are connected with each company's own keys, and Trello and GitHub through the company's Zer0, so they are
   unaffected.
8. **Isolation.** Every table carries the company's id, every query filters on it, and the database refuses a row
   that points at another company's row. An admin's session holds the one company they signed in to; no URL,
   form field or header can change it. Each company has its own Slack workspace and bot token, its own sources and
   credentials, corrections, conversations and budget.

Not built: per-company Anthropic keys (your key is shared, and so is the model bill), billing or plans,
organization-wide Slack Enterprise Grid installs, and a super-admin console (use SQL).

### Zer0 identity: Sign in with Google and who may use tools0

Zer0 is the identity hub for all the agents (contract v1, [spec/zer0-identity.md](spec/zer0-identity.md)) and the
only way in: there is no other admin sign-in and no anonymous MCP tool call. Hosted mode refuses to start without
`TOOLS0_ZER0_ISSUER`, `TOOLS0_ZER0_CLIENT_ID` and `TOOLS0_ZER0_CLIENT_SECRET`.

- **MCP.** tools0 verifies the `X-Zer0-Identity` header Zer0 sends with each tool call (signed
  by Zer0, keys from its JWKS). The person's Zer0 tenant must be the tenant of the MCP token (set
  `TOOLS0_ZER0_TENANT_MAP=zer0slug:tools0slug` if the slugs differ), and they need the tools0 role `viewer` (or
  `editor` to create a Linear issue; Trello writes are decided by Zer0 when it lends `trello:write`). Refusals come back as tool errors with a plain reason; a call
  without the header is always refused. The MCP bearer token still authenticates the calling service. Which documents an answer may use
  is still decided by the audience Zer0 sends, as before.
- **Admin sign-in.** Set `TOOLS0_ZER0_CLIENT_ID` (normally `tools0`) and `TOOLS0_ZER0_CLIENT_SECRET` from
  tools0's client registration at Zer0, and register the redirect URI `<TOOLS0_PUBLIC_URL>/auth/zer0/callback`
  there (hosted: `https://tools0.smalltech.in/auth/zer0/callback`). The sign-in page then shows **Sign in with
  Google**; a person gets in when Zer0 gives them the **tools0 `admin` role** in their company. tools0 keeps its own
  session (8 hours idle, 12 hours at most); signing out of tools0 does not sign you out of Zer0.
- **Removed.** Sign in with Slack for admins, the operator password (`TOOLS0_ADMIN_PASSWORD`), the "this machine"
  shortcut, the admin email list and the switches `TOOLS0_LEGACY_LOGIN` and `TOOLS0_REQUIRE_IDENTITY` are gone.
  For local development point tools0 at a Zer0 (and register `http://localhost:8080/auth/zer0/callback` there).

## Use

- Mention it in a channel: `@tools0 what is our refund policy?` It answers in a thread.
- Reply in that thread to ask a follow-up. No mention needed.
- Send it a direct message for a private conversation.
- React 👍 or 👎 to an answer. On 👎 tools0 asks what was wrong; reply in the thread with
  the right answer (or just reply "that's wrong, it's actually…" at any time) and it goes
  to the admins as a pending correction. It changes nothing until an admin approves it.
- Admins review corrections on the **Corrections** page (`/admin/corrections`): approve
  (optionally after editing the wording), reject, or un-approve later. The same page lists
  answers that got a 👎. The **Costs** page (`/admin/costs`) shows spend per day and the
  most expensive questions.
- Approved corrections outrank documents. When one shapes an answer, tools0 says so, for
  example "per Arjun's correction on 2 Nov". A correction made in a DM is credited to
  "a teammate", never by name.

- Ask what people said: Slack threads in the channels you chose are searched together with the
  documents. A private channel's messages only appear in answers shown to people who are all in it.

- Ask about work in progress too: "what is the status of ENG-12?", "what is on the roadmap
  board?". Linear issues and Trello cards are searched together with the documents.

Each answer lists its sources with the exact passage it relied on. When tools0 is unsure
it says so, asks a clarifying question, or names who might know.

- **Repeat questions.** On the **Channels** page (`/admin/channels`) tick the channels where tools0
  may answer without being asked. Nothing is ticked by default. In a ticked channel, when someone
  posts a question that tools0 has already answered in a channel before, tools0 replies in a thread on
  that message with "This looks like something we've covered before. Here's what I found:" and a fresh
  answer from your current sources and approved corrections (never a copy of the old one). It speaks up
  at most `TOOLS0_PROACTIVE_MAX_PER_HOUR` times an hour per channel, with a two-minute pause between
  answers, never in a direct message, never on a message that already has replies, and only when it is
  confident. It uses the same rules about who may see which documents as an @mention. A 👎 on one of
  these answers counts like any other and keeps tools0 quiet in that channel for a day. Questions asked in
  direct messages are never used to recognise repeats.
- **Old documents.** When an answer cites a document last updated more than `TOOLS0_STALE_DAYS` days ago,
  a line under the sources says "Based on a document last updated March 2023. It may be out of date."
- **Insights.** The **Insights** page (`/admin/insights`, 7, 30 or 90 days) shows totals (questions,
  👍 and 👎, how many repeat answers were offered, spend), the top question **themes** (one AI call,
  kept for six hours; **Refresh themes** repeats it at most every ten minutes), **knowledge gaps**
  (questions with no answer, low confidence or a 👎, with how often a similar one came up), the old
  documents people rely on, and how repeat answers were received. For each old document, **Ask the
  owner to review** sends the owner (found in Slack by email) a short direct message, at most once
  per document in 14 days; tools0 never does this by itself. Direct-message and private-channel questions (and any whose channel privacy is unknown) are only counted,
  never shown, quoted or sent to the themes model, and a question whose answer used a private source (a private channel, a
  mailbox) is shown as "Question not shown (private source)".
- **Weekly digest.** On the Insights page choose a channel (and invite `@tools0` to it); tools0 then posts
  a short summary of the last 7 days there on `TOOLS0_DIGEST_CRON`, once a week, and **Post digest now**
  sends one immediately. Nothing is posted until a channel is chosen, or when this month's budget is used
  up. The digest never contains direct-message questions, who asked, private-source content or
  questions from private channels. The AI calls behind repeat-question checks and themes are billed to the
  monthly cap too; the **Costs** page shows them on their own line.

## Deploying to Cloud Run

tools0 can run on Google Cloud Run in the project `ai-agent-boilerplate0` (region `us-central1`), sharing the existing
Cloud SQL Postgres instance `ai-agent-db` with the other apps. Everything is driven by `deploy/deploy.sh` (a dry run
unless you pass `--apply`) and the GitHub Actions workflow `.github/workflows/deploy.yml`.

> **Status.** Everything described here is implemented and tested in this repository: the `Dockerfile`, `PORT`
> handling, the small database pool, database auto-creation, the password-protected status page, the HTTP transport
> for the single-company Slack app (`TOOLS0_SLACK_TRANSPORT=http`) with the request held open while an answer is
> produced, the job entrypoint (`--tools0.job=sync` / `--tools0.job=digest`), `TOOLS0_INTERNAL_SCHEDULER=false`, the
> "Sync now" button that starts the sync job (`TOOLS0_SYNC_JOB_NAME`, `TOOLS0_GCP_PROJECT`, `TOOLS0_GCP_REGION`),
> `deploy/deploy.sh` and the workflow. What can only be checked on the real cloud (metadata-server token, the Cloud Run
> Admin API call, real cold-start timing and Slack's retry behaviour) is listed in the build journal.

### How it runs

- **Scale to zero.** One Cloud Run service `tools0` (`--min-instances 0 --max-instances 1`, 1 vCPU, 1 GiB, request-based
  CPU). When nobody uses it there is no instance and nothing to pay for. With request-based CPU the container gets
  almost no CPU whenever no request is in flight, so tools0 never does work after a response (see "Hold-open" below).
- **Cold start.** The first request after idle starts a container (about 10 seconds plus the first-boot migrations only
  once). A Slack message right after a quiet spell is answered a few seconds late. The first event often reaches the
  new instance before its background Slack registration has finished: tools0 then registers the workspace on the spot
  (one `auth.test` call, shared by all events that arrive meanwhile) instead of dropping the message.
- **Hold-open.** Slack wants an answer within 3 seconds, but an answer takes longer, and anything left running after the
  response is frozen by Cloud Run. So with `TOOLS0_SLACK_TRANSPORT=http` the `/slack/events` and `/slack/interactions`
  requests are held open until the work (the answer, a follow-up, a thumbs-down prompt, a draft button) is finished, at
  most `TOOLS0_SLACK_HOLD_OPEN_SECONDS` (default 270, under Cloud Run's 300 s request timeout), and then answered 200 with an
  empty body. Slack gives up waiting after 3 seconds and sends the same event again with `X-Slack-Retry-Num`; tools0
  answers every retry, and any event it already has in hand, with an immediate 200 and does not run it twice. The
  held request keeps running after Slack hangs up, so the answer is still posted. Slack may show "failed to deliver"
  or "your app didn't respond in time" for the first attempt in its event log; that is expected and harmless.
- **Slack over HTTP, not Socket Mode.** A scaled-to-zero service cannot hold a websocket, so Slack sends events to
  `$PUBLIC_URL/slack/events` and button clicks to `$PUBLIC_URL/slack/interactions`.
- **Background work is a Cloud Run Job, not a thread.** Document syncs and the weekly digest run as the Cloud Run Jobs
  `tools0-sync` and `tools0-digest` (the same image, started with `--tools0.job=sync` / `--tools0.job=digest`), triggered by
  Cloud Scheduler: `tools0-sync` every 15 minutes (`*/15 * * * *`), `tools0-digest` on Monday 09:00 (`0 9 * * 1`, in
  `TOOLS0_TIMEZONE`, default UTC). Scheduler calls the Cloud Run Jobs `run` API with an OAuth token of its caller
  account (`SCHEDULER_SA` in the deploy script, the account the infra repo configures). The in-app scheduler is off in the service (`TOOLS0_INTERNAL_SCHEDULER=false`): no timer runs in the
  service at all. A job starts the same image without a web server and without Slack listeners, registers the Slack
  workspace from `TOOLS0_SLACK_BOT_TOKEN`, does its work and exits (0 = it ran; a source that failed is recorded in the
  sync log and does not fail the job; non-zero = the job itself crashed). `tools0-sync` syncs every configured source of
  every active company; `tools0-digest` posts the weekly digest once per company per week. Two syncs of one source (two
  job runs, or a job and the service) are kept apart by a Postgres advisory lock; the loser logs "skipped" and stops.
- **Sync now.** With `TOOLS0_SYNC_JOB_NAME` set, the Sources page "Sync now" buttons (Drive, Linear, Trello, Grain, Figma,
  Gmail, Slack history) start `tools0-sync` for that one source through the Cloud Run Admin API (the runtime account `tools0-run` needs
  `run.jobs.runWithOverrides`; the `jobs` step of the deploy script grants `roles/run.developer` on `tools0-sync`, because
  `roles/run.invoker` alone does not cover per-run arguments). The page says "A sync was requested. It starts in a few seconds; this page refreshes while it runs." and
  the run appears when the job starts; if the request fails it says "Could not start the sync job (...). It will run at
  the next scheduled time." The "is a sync running" state on the pages is read from the database, so it is right
  while a job in another process is syncing; a run marked RUNNING for over 3 hours shows as Interrupted.
- **Shared database.** The instance `ai-agent-db` (Postgres 17, private IP `10.110.112.7`, SSL required) holds about ten
  apps and allows 90 connections in all, so tools0 keeps a pool of at most 5 (`TOOLS0_DB_POOL_MAX`). tools0 gets its own
  role `tools0_app` (created with `gcloud sql users create`, so it may `CREATE DATABASE`) and its own database `tools0`,
  which the app creates itself on first boot (`TOOLS0_AUTO_CREATE_DATABASE=true`: it connects to the `postgres`
  database as that role, takes an advisory lock and runs `CREATE DATABASE "tools0"` if it is missing, so the role owns
  it). Cloud Run reaches the private IP through Direct VPC egress (`--network default --subnet default --vpc-egress
  private-ranges-only`). The URL is `jdbc:postgresql://10.110.112.7:5432/tools0?sslmode=require`.
- **Admin access.** `/admin/**` and the status page `/` need Sign in with Google via Zer0 (role `admin` for tools0);
  `/health` is public and returns only `{"status":"ok","version":"<short sha>"}` (503 with `"error"` when the database is down; zer0 `spec/agent-standard.md` section 4). The service refuses to start without `TOOLS0_ZER0_ISSUER`,
  `TOOLS0_ZER0_CLIENT_ID` and `TOOLS0_ZER0_CLIENT_SECRET` (see "Zer0 identity" above).
- **Own service account.** The service and both jobs run as `tools0-run@ai-agent-boilerplate0.iam.gserviceaccount.com`
  (`SA` in the deploy script), not the default compute account. It can read only tools0's secrets and start
  `tools0-sync` (`roles/run.developer`); the account and its grants are managed in the infra repo.
- **Secrets live in Secret Manager.** Project `ai-agent-boilerplate0`, always version `latest`, attached with
  `--set-secrets` to the service and both jobs, so neither GitHub nor the deploy ever sees the values:

  | Env var | Secret |
  |---|---|
  | `TOOLS0_SLACK_BOT_TOKEN` | `tools0-slack-bot-token` |
  | `TOOLS0_ENCRYPTION_KEY` | `tools0-encryption-key` (encrypts stored grants; change it only as in "Rotating `TOOLS0_ENCRYPTION_KEY`" below) |
  | `TOOLS0_ENCRYPTION_KEY_PREVIOUS` | `tools0-encryption-key-previous` (optional, only during a key rotation; attached only when the secret has an enabled version) |
  | `TOOLS0_LLM_API_KEY` | `tools0-router0-api-key` (the router0 key, see "Model set by the deployment"; the hosted deployment has no Anthropic key) |
  | `TOOLS0_DATABASE_PASSWORD` | `tools0-database-password` |
  | `TOOLS0_GOOGLE_OAUTH_CLIENT_SECRET` | `tools0-google-oauth-client-secret` |
  | `TOOLS0_ZER0_CLIENT_SECRET` | `tools0-zer0-client-secret` |
  | `TOOLS0_CRON_TOKEN` | `tools0-cron-token` (reserved) |

  `deploy.sh --apply` checks that each secret exists (by name only) before deploying. The other settings are plain
  environment variables from the GitHub environment `production`, among them the required `TOOLS0_LLM_BASE_URL`
  (`https://api.router0.smalltech.in/v1`) and `TOOLS0_LLM_MODEL` (`claude-sonnet-5-5`) and the optional
  `TOOLS0_LLM_INPUT_PRICE` / `TOOLS0_LLM_OUTPUT_PRICE` (variables).
- **Rotating a secret.** Add a new version (`printf %s "$NEW" | gcloud secrets versions add tools0-router0-api-key
  --data-file=- --project ai-agent-boilerplate0`, or in the console), then deploy again (Actions -> Deploy, steps
  `deploy jobs`): a running revision keeps the value it started with. For the database password, also run
  `deploy/deploy.sh --apply --step db-user` (it sets the role's password from the secret) right before the deploy.
  `TOOLS0_ENCRYPTION_KEY` is different: stored grants are encrypted with it, so follow the next item.
- **Rotating `TOOLS0_ENCRYPTION_KEY`.** The optional `TOOLS0_ENCRYPTION_KEY_PREVIOUS` (same format) holds the key
  being retired. While it is set, tools0 decrypts with the current key and then the previous one, always encrypts
  with the current key, and at every start (service and jobs) re-encrypts each stored value that only the previous
  key can read: `source_credential.encrypted_refresh_token`, `source_credential.encrypted_secret`,
  `slack_installation.encrypted_bot_token` and `model_provider.api_key_encrypted`, one transaction per table. It is
  idempotent and logs only counts. A value neither key can decrypt is left as it is and counted as unreadable.
  1. Create the secret `tools0-encryption-key-previous` with the **current** value of `tools0-encryption-key` (copy
     it in Secret Manager without printing it), and make sure `tools0-run@` can access it like the other secrets.
  2. Add a new version of `tools0-encryption-key` made with `openssl rand -base64 32`.
  3. Deploy (steps `deploy jobs`). `deploy.sh` sees that `tools0-encryption-key-previous` exists and attaches it as
     `TOOLS0_ENCRYPTION_KEY_PREVIOUS`.
  4. Check the service log for `Key rotation: <table>.<column>: re-encrypted N ...` per column and `Key rotation
     done: re-encrypted N value(s) ...; M value(s) unreadable`. M should be 0 (anything else was already unreadable
     before the rotation, and its source needs reconnecting).
  5. Delete the secret `tools0-encryption-key-previous` and deploy again: `--set-secrets` replaces the whole set, so
     the variable disappears from the service and jobs. Disable the old version of `tools0-encryption-key`.

  Locally the same works with `.env`: set `TOOLS0_ENCRYPTION_KEY_PREVIOUS` to the old key and
  `TOOLS0_ENCRYPTION_KEY` to the new one, start tools0 once, check the log, then remove the previous key.
- **Cost.** A few US dollars a month at current list prices (mostly Cloud Scheduler and the job runtime every 15
  minutes; the service itself is free while idle). Check the Cloud Run pricing page.
- **No data migrates from your laptop.** The hosted database `tools0` starts empty; documents re-sync from Drive after
  you connect Google Drive again on the hosted Sources page.

### One-time setup

1. **Secret Manager and GitHub environment.** The seven secrets in the table above must exist in Secret Manager
   (created with their values outside this repo; never paste a secret into a chat or an issue). Then Repository
   Settings -> Environments -> New environment `production`, and add the settings below (Add environment secret /
   Add environment variable).

   | Name | Kind | Purpose |
   |---|---|---|
   | `TOOLS0_GOOGLE_OAUTH_CLIENT_ID` | secret | Google OAuth web client id for Drive sign-in (its secret is in Secret Manager) |
   | `TOOLS0_ZER0_ISSUER`, `TOOLS0_ZER0_CLIENT_ID` | variable | Zer0's public URL; tools0's client id at Zer0 (`tools0`). Required: the deploy and the app refuse to run without them |
   | `TOOLS0_ZER0_TENANT`, `TOOLS0_ZER0_TENANT_MAP` | variable, optional | Zer0 tenant hint for sign-in; `zer0slug:tools0slug` mapping when slugs differ |
   | `TOOLS0_PUBLIC_URL` | variable, optional | default `https://tools0.smalltech.in` |
   | `TOOLS0_TENANT_SLUG`, `TOOLS0_TENANT_NAME` | variable, optional | default `smalltech`, `smallTech` |
   | `TOOLS0_MONTHLY_BUDGET_USD` | variable, optional | default `100` |
   | `TOOLS0_LLM_BASE_URL`, `TOOLS0_LLM_MODEL` | variable, required | `https://api.router0.smalltech.in/v1`, `claude-sonnet-5-5` |
   | `TOOLS0_LLM_INPUT_PRICE`, `TOOLS0_LLM_OUTPUT_PRICE` | variable, optional | `2.00`, `10.00` (USD per million tokens) |
   | `TOOLS0_SLACK_HISTORY_DAYS`, `TOOLS0_GRAIN_HISTORY_DAYS`, `TOOLS0_GMAIL_HISTORY_DAYS`, `TOOLS0_PROACTIVE_MAX_PER_HOUR`, `TOOLS0_STALE_DAYS`, `TOOLS0_AGENT_MAX_STEPS`, `TOOLS0_NEW_TENANT_BUDGET_USD`, `TOOLS0_TIMEZONE`, `TOOLS0_DB_POOL_MAX` | variable, optional | same meaning as in [.env.example](.env.example); unset = app default |

   `TOOLS0_SLACK_APP_TOKEN` is not needed in HTTP mode.
2. **Trust GitHub (once, by someone who can administer IAM):** `deploy/deploy.sh --step wif` to review, then
   `deploy/deploy.sh --apply --step wif`. It creates the Workload Identity provider `tools0-github` (pool `github`),
   restricted to `smallTechOrg/tools0`, and lets the existing deployer service account be impersonated from it.
3. **Create the role (once):** `deploy/deploy.sh --apply --step db-user`, as someone who may read the secret
   `tools0-database-password` (the step sets the role's password to its latest version without printing it).
   Re-running sets the password again.
4. **First deploy, by hand or from the workflow.** Stop the laptop tools0 first (see below). Review the plan with a dry
   run, then apply: Actions -> Deploy -> Run workflow (tick *Dry run* first; the default steps are `deploy jobs`), or
   locally with the non-secret variables exported: `deploy/deploy.sh`, then `deploy/deploy.sh --apply`. The first boot creates
   the database and runs the migrations (allow up to 3 minutes; the startup probe waits for `/health`).
5. **Scheduler (once, and when a schedule changes):** `deploy/deploy.sh --apply --step scheduler` (enables
   `run.googleapis.com` and `cloudscheduler.googleapis.com`, creates/updates `tools0-sync` and `tools0-digest`).
   Run the workflow with `steps` = `deploy jobs scheduler` if the deployer account may do this.
6. **Domain (once):** `deploy/deploy.sh --apply --step domain` creates the Cloud Run domain mapping for
   `tools0.smalltech.in` and the step prints the DNS record to add: `CNAME tools0 -> ghs.googlehosted.com.` Deploys pass
   `--no-default-url`, so the service is reachable only on its domain, never on a `run.app` URL.

### Slack app changes (the owner makes these in api.slack.com)

Edit the same Slack app you already use for the laptop version, once the service is live:

1. Open https://api.slack.com/apps, choose the app, then **App Manifest**. Paste the contents of
   [slack/manifest-hosted.yml](slack/manifest-hosted.yml) (same scopes and bot events as `slack/manifest.yml`; it turns
   Socket Mode off, sets the Event Subscriptions Request URL to `https://tools0.smalltech.in/slack/events` and the
   Interactivity Request URL to `https://tools0.smalltech.in/slack/interactions`) and save. If the service is not on
   `tools0.smalltech.in` yet, change both URLs in the pasted text.
   *By hand instead:* Settings -> Socket Mode -> off; Event Subscriptions -> on, Request URL
   `https://tools0.smalltech.in/slack/events` (it must show *Verified*, so the service has to be deployed with
   `TOOLS0_SLACK_SIGNING_SECRET` set), keep the existing bot events; Interactivity & Shortcuts -> on, Request URL
   `https://tools0.smalltech.in/slack/interactions`.
2. **Basic Information -> App Credentials -> Signing Secret:** add it as a version of the Secret Manager secret
   `tools0-slack-signing-secret` (`gcloud secrets create tools0-slack-signing-secret --data-file=-` once, then
   `gcloud secrets versions add ... --data-file=-`; grant `tools0-run` secretAccessor), then deploy again: deploy.sh
   mounts it as `TOOLS0_SLACK_SIGNING_SECRET` once it has an enabled version. (The Request URL check in step 1 only passes once the service runs
   with that secret.)
3. **Install App -> Reinstall to Workspace** so the changed settings apply. The bot token stays the same; no app-level
   token (`xapp-`) is needed any more.
4. **Stop the laptop instance** (below).

**Stop the laptop first.** Once the app uses HTTP events, a tools0 on your laptop in Socket Mode no longer receives
anything; do not run it against the same Slack app. Two tools0 instances against one workspace would split events.

### Google Drive redirect URI

On the Google OAuth client add the authorised redirect URI `$TOOLS0_PUBLIC_URL/admin/sources/google/callback`
(`https://tools0.smalltech.in/admin/sources/google/callback`), then
open `/admin/sources` on the hosted URL and connect Google Drive.

### Checking, rollback

- `deploy/deploy.sh --step verify` (read-only): service URL, `curl /health` (expect `{"status":"ok","version":"<short sha>"}`; the first call
  after idle takes a few seconds), the Scheduler jobs.
- Sign in at `/admin` with Google via Zer0 (you need the tools0 role `admin` in Zer0).
- Rollback: `deploy/deploy.sh rollback` lists revisions; `deploy/deploy.sh --apply rollback <REVISION>` sends all traffic
  to one. The database is not rolled back (migrations only move forward), and the jobs keep the image they were last
  deployed with until `deploy/deploy.sh --apply --step jobs`.
- Local build: the image needs no `.env`; `.dockerignore` and `.gcloudignore` keep `.env`, `.git`, `.claude` and
  `target` out of the upload.

### Variables the hosted setup uses

`PORT` (set by Cloud Run; overrides `TOOLS0_PORT`), `TOOLS0_DATABASE_URL` (use `?sslmode=require`),
`TOOLS0_DATABASE_USER`, `TOOLS0_DATABASE_PASSWORD`, `TOOLS0_AUTO_CREATE_DATABASE` (default `false`), `TOOLS0_DB_POOL_MAX`
(default 5), `TOOLS0_ZER0_ISSUER`, `TOOLS0_ZER0_CLIENT_ID`, `TOOLS0_ZER0_CLIENT_SECRET`, `TOOLS0_SLACK_TRANSPORT` (`socket` default, `http` hosted),
`TOOLS0_SLACK_SIGNING_SECRET`, `TOOLS0_SLACK_HOLD_OPEN_SECONDS` (default 270), `TOOLS0_INTERNAL_SCHEDULER` (default
`true`; `false` hosted), `TOOLS0_SYNC_JOB_NAME`, `TOOLS0_GCP_PROJECT`, `TOOLS0_GCP_REGION` (the last three: "Sync now"
starts the job). With none of the new settings set, tools0 behaves exactly as on a laptop: Socket Mode, in-process
timers, in-process "Sync now".

### Running a job by hand

`java -jar tools0.jar --tools0.job=sync` (optionally `--tools0.job.tenant=<id> --tools0.job.source=<id>`) or
`--tools0.job=digest` starts tools0 without a web server, runs once and exits with 0 (ran), 1 (crashed) or 2 (bad
arguments). It needs the same database settings as the service. Cloud Run Jobs start it this way.

## Test

```
./mvnw verify
```

Tests run against the real `tools0_test` Postgres database on localhost (set `TOOLS0_TEST_DATABASE_URL` to use
another database or host; it defaults to `jdbc:postgresql://localhost:5432/tools0_test`). They never use real Slack,
Drive or Anthropic credentials. `com.tools0.isolation` holds the two-company tests that prove one company
never sees or changes the other's data.

## Design

- [spec/brief.md](spec/brief.md) — what tools0 is and the decisions behind it
- [spec/architecture.md](spec/architecture.md) — stack, layout, data model, access model
- [spec/agent.md](spec/agent.md) — how the agent searches, answers and verifies quotes
- [spec/capabilities.md](spec/capabilities.md) — behaviour, capability by capability
- [spec/mcp.md](spec/mcp.md) — the MCP server Zer0 calls
- [spec/zer0-identity.md](spec/zer0-identity.md) — Zer0 identity on MCP calls and Sign in with Google
- [spec/roadmap.md](spec/roadmap.md) — phases
