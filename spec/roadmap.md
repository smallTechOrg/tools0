# Roadmap

Every phase ends in something the team can try in Slack. Gate commands run from the repo
root.

## Phase 0 — Scaffold

- **Goal.** A Spring Boot app that boots with no credentials, connects to Postgres, runs
  migrations and serves `/health`.
- **Gate.** `./mvnw -q verify` then `./mvnw spring-boot:run` and
  `curl -sf localhost:$TOOLS0_PORT/health` returns `"status":"ok"`.

## Phase 1 — Drive answers in Slack

- **Goal.** @tools0 answers from indexed Google Drive docs with links and quoted snippets,
  in a thread with follow-ups.
- **Slices (disjoint paths).**
  1. *Knowledge + Drive sync* — `knowledge/`, `source/`, `source/drive/`, migration for
     `source`, `document`, `sync_run`. Capability C2.
  2. *Agent* — `agent/`. Capability C3 and `agent.md`. Depends only on the
     `DocumentRepository` interface.
  3. *Slack + conversation log* — `slack/`, `conversation/`, migration for
     `conversation`, `interaction`, `slack/manifest.yml`. Capability C1.
  4. *Status page* — `web/`. Capability C4.
  5. *Connect Google Drive* — `web/admin/`, `crypto/`, changes in `source/drive/`,
     migration V2. Replaces the service account. Capability C2.
- **Gate.** `./mvnw -q verify` (unit and Postgres integration tests for every slice),
  plus a live check with real keys: one sync run against the real Drive prints a
  non-zero document count, and one real question through `AgentService` returns an
  answer with at least one verified citation.
- **User test.** On the Sources page: connect Google Drive, pick a folder, sync now.
  In Slack: @tools0 with a question whose answer is in a Drive doc; check
  the link and quote; ask a follow-up in the thread without @; DM it; ask something
  that is not in any doc.
- **Deferred.** Everything in Phases 2–7. The status page is read-only and unprotected
  on localhost.

## Phase 2 — Feedback, corrections, admin dashboard

- **Goal.** 👎/👍, reply-to-correct, admin review queue, corrections applied and cited,
  cost totals. Capabilities C5, C6.
- **Gate.** `./mvnw -q verify`; live: a correction approved on the dashboard changes the
  answer to the same question and is cited.
- **User test.** 👎 an answer, correct it in thread, approve it on the dashboard, ask
  again.

## Phase 3 — Linear and Trello

- **Goal.** Answers draw on Linear and Trello; tools0 can create an issue or card on
  request. Capability C7.
- **Gate.** `./mvnw -q verify`; live sync of both tools prints non-zero counts.
- **User test.** Ask the status of a known issue; ask tools0 to file one.

## Phase 4 — Grain and Slack history, audience-aware access

- **Goal.** Grain notes and Slack history as knowledge; restricted sources honoured by
  conversation audience. Capability C8.
- **Gate.** `./mvnw -q verify` including audience-filter tests; live sync counts.
- **User test.** Ask in a public channel about something said only in a private channel
  (must not leak); ask the same in that private channel (must answer).

## Phase 5 — Gmail

- **Goal.** Per-owner mail knowledge via domain-wide delegation. Capability C9.
- **Gate.** `./mvnw -q verify`; live sync of one mailbox.
- **User test.** DM tools0 about an email only you received; a colleague asks the same
  and gets nothing from your mail.

## Phase 6 — Proactive and insights

- **Goal.** Repeat-question answers in opted-in channels, stale-doc flags, weekly
  insights. Capability C10.
- **Gate.** `./mvnw -q verify`; live: a repeated question in an opted-in channel gets an
  unprompted answer.

## Phase 7 — Multi-tenant onboarding

- **Goal.** A second company can install and connect its own tools. Capability C11.
- **Gate.** `./mvnw -q verify` including cross-tenant isolation tests.
- **7a (done).** Explicit tenants everywhere, a Slack workspace registry with a client per tenant, per-tenant
  budget and suspension, an isolation audit and two-tenant isolation tests. The pilot is unchanged.
- **7b (done).** Self-serve onboarding: Add to Slack (OAuth v2) creates or renews a tenant and stores its bot
  token encrypted; Slack events and interactivity over HTTP with signature verification, routed by workspace
  (Socket Mode stays for the pilot); Sign in with Slack for each company's admins (since replaced by Sign in
  with Google via Zer0, the only admin sign-in); a public landing page and a per-company Start checklist. Intentionally not built: per-tenant Anthropic keys
  (the operator's key is shared), billing and plans, org-wide Enterprise Grid installs, a super-admin console
  (limits are set in SQL).

## Phase 11 — Google files by link, Linear and Trello updates for Zer0 (SMA-191)

- **Goal.** Zer0 can open a Google file from a link and list a Drive folder as the asking person, comment on a Doc,
  and look up, update and comment on existing Linear issues and Trello cards (contracts: zer0 `spec/roadmap.md`
  phases 7 and 9, plus `drive_list_folder`). Builds on Phase 9 (delegation); no new Google scope.
- **Built.** `mcp/GoogleFileTools` (`open_google_file`, `drive_list_folder`, `comment_google_doc`),
  `mcp/TrackerTools` (`linear_get_issue`, `linear_update_issue`, `linear_comment`, `trello_get_card`,
  `trello_update_card`, `trello_comment`), `DriveClient.describe`, `read`, `listChildren`, `addComment`,
  `DriveReadException`, the new `LinearClient` and `TrelloClient` calls, `Outcome` error codes
  (`structuredContent.error`), undeclared-argument refusal for these tools.
- **Verify by hand.** After Phase 9's setup, as a viewer: `open_google_file` with a Sheet link shows every tab;
  `drive_list_folder` of a folder you copied files into lists them with `total`. As an editor: `comment_google_doc`
  returns a link that opens the comment; `linear_update_issue` with `state` Done moves the issue;
  `trello_update_card` with `list` moves the card; both comment tools add a comment.

## Phase 10 — Gmail attachments to Drive (SMA-186)

- **Goal.** Zer0 can find an attachment of the asking person's own Gmail and save it into a Drive folder, optionally
  converted to a Google format, as that person. Capability C15. Builds on Phase 9 (delegation).
- **Built.** `mcp/GmailActions` (`gmail_list_attachments`, `gmail_save_attachment_to_drive`), `GmailClient.messageIds`,
  `attachments`, `attachment`, `DriveClient.uploadFile`.
- **Verify by hand.** After Phase 9's setup, as an editor: `gmail_list_attachments` with `query` of a mail you
  received; then `gmail_save_attachment_to_drive` with its `message_id`, `attachment_id` and a `folder_id`; the file
  opens from the returned link and you own it. Repeat with `convert: true` on a docx.

## Phase 9 — Acting as the requesting person (SMA-185)

- **Goal.** Drive writes (C13) run as the person asking through Google Workspace domain-wide delegation, and any
  tenant with Google Workspace onboards itself from the Sources page with tools0's own service account. Capability
  C14. Existing tenants keep working unchanged: delegation only applies after *Check access* passes.
- **Built.** `DriveDelegation`, `WorkspaceAccess`, `WorkspacePanel`/`WorkspaceController`, key resolution in
  `GmailConnection`, `actAs` on the `DriveClient` write methods, the identity passed from `/mcp` to `DriveActions`,
  keyless signing (`IamJwtSigner`) and `TOOLS0_GOOGLE_DELEGATION_SERVICE_ACCOUNT` / `TOOLS0_GOOGLE_DELEGATION_CLIENT_ID` in `.env.example`, README and `deploy/deploy.sh`.
- **Operator step.** Create the keyless delegation service account (no roles), give the runtime
  account Service Account Token Creator on it, enable the APIs, set the two env vars, deploy. **Each tenant's admin:** Admin console > Security > API controls >
  Domain-wide delegation, add tools0's client ID with the three scopes shown on the Sources page, then *Check access*.
- **Verify by hand.** Sources page > Google Workspace access shows the client ID and scopes; after authorising,
  *Check access* shows three OK rows and the domains; as an editor, `drive_copy_file` of a file shared only with you
  copies it and you own the copy.

## Phase 8 — Drive document writes (SMA-180)

- **Goal.** Zer0 can create a Google Doc, Sheet, Slides file or folder, copy (clone) a file and move a file to
  another folder in the tenant's Drive over MCP, with the result's link, and the index follows. Capability C13.
  Scope `drive` replaces `drive.readonly`; existing tenants reconnect Google once.
- **Pinned interface** (slice b builds against this; slice a implements it exactly).

  ```java
  // source/drive/DriveItem.java (new)
  /** A file or folder as Drive returned it after a write. parentIds may be empty, never null. */
  public record DriveItem(String id, String name, String mimeType, String webViewLink, List<String> parentIds) {}

  // source/drive/DriveClient.java (added; existing methods unchanged)
  String PLAIN_TEXT = "text/plain";
  String MARKDOWN = "text/markdown";

  /** Text a new Google Doc starts with. mediaType is PLAIN_TEXT or MARKDOWN; Drive converts it into the Doc. */
  record DocText(String mediaType, String text) {}

  /**
   * Creates a Google Doc, Sheet, Slides file or folder. mimeType is DriveText.GOOGLE_DOC, GOOGLE_SHEET,
   * GOOGLE_SLIDES or FOLDER (anything else: IllegalArgumentException). parentId empty: the top of My Drive.
   * docText only with GOOGLE_DOC (else IllegalArgumentException).
   */
  DriveItem createFile(long tenantId, String name, String mimeType, Optional<String> parentId,
                       Optional<DocText> docText) throws IOException;

  /** Copies one file. newName empty: Drive's default name. parentId empty: the original's folder. */
  DriveItem copyFile(long tenantId, String fileId, Optional<String> newName, Optional<String> parentId)
          throws IOException;

  /** Moves a file or folder into newParentId, out of all its current folders. Returns the moved item. */
  DriveItem moveFile(long tenantId, String fileId, String newParentId) throws IOException;
  ```

  Errors of the three methods (as for the existing ones): `SourceAccessException` with
  `GoogleDriveClient.NOT_CONNECTED_MESSAGE`, `RECONNECT_MESSAGE` or the new `WRITE_SCOPE_MESSAGE` (read-only
  grant); `IOException` with the new `NOT_FOUND_MESSAGE`, `NO_PERMISSION_MESSAGE`, or "Google Drive did not accept
  the request: <reason>". Texts in C13. New constants elsewhere: `GoogleOAuth.DRIVE_SCOPE`,
  `GoogleOAuth.Grant.canWriteDrive()`.

  `FakeDriveClient` additions (test code, owned by slice a, used by slice b):
  - `public boolean readOnlyGrant;` (false after `reset()`): the three write methods throw
    `SourceAccessException(GoogleDriveClient.WRITE_SCOPE_MESSAGE)`. `revoked` applies to them too.
  - `public final List<String> writes`: one entry per accepted write call, `create:<mimeType>:<name>`,
    `copy:<fileId>`, `move:<fileId>:<newParentId>`; cleared by `reset()`. Empty means Drive was not written.
  - `public final Map<String, DriveClient.DocText> docTexts`: the `docText` each created Doc got, by new id.
  - `public String parentOf(String id)`: the parent of a file or folder, null when unknown.
  - New ids are `new-1`, `new-2`, … per fake; links `https://drive.example/<id>`. A created folder is a fake folder;
    a created Doc, Sheet or Slides file is a fake file (modified now, content the doc text or empty), so a sync
    indexes it. No `parentId` means `root` (`MY_DRIVE`); a copy without one goes in the original's folder.
  - An unknown file or target folder id (other than `root`): `IOException(GoogleDriveClient.NOT_FOUND_MESSAGE)`.
    Copying a folder: `IOException("Google Drive did not accept the request: fileNotCopyable")`.
- **Slices (disjoint paths).**
  1. *a. Drive client and OAuth scope* — `source/drive/DriveClient.java`, `source/drive/DriveItem.java` (new),
     `source/drive/GoogleDriveClient.java` (the calls and error mapping in architecture.md, "Drive writes"),
     `source/drive/GoogleOAuth.java`, `source/drive/HttpGoogleOAuth.java`; tests
     `source/drive/FakeDriveClient.java`, `source/drive/FakeGoogleOAuth.java` (grants `DRIVE_SCOPE`),
     `source/drive/GoogleDriveClientHttpTest.java` (request shapes of create with and without text, copy, get and
     update, `supportsAllDrives=true` on each, `addParents`/`removeParents`, the insufficient-scope 403, 403
     `insufficientFilePermissions`, 404; the update may arrive as `PATCH` or as `POST` with
     `X-HTTP-Method-Override: PATCH`), `source/drive/HttpGoogleOAuthTest.java` (authorization URL asks for
     `drive`, `canReadDrive` for both scopes, `canWriteDrive` only for `drive`); `README.md` (tenants reconnect
     Google once to enable Drive writes).
  2. *b. MCP Drive tools* — `mcp/DriveActions.java` (new `@Component`, shaped like `ToolActions`: `NAMES`,
     `definitions()`, `call(tenantId, name, args)`; uses `DriveConnection`, `DriveClient`, `DriveConnector` and
     `job/SyncNow`), `mcp/DocsTools.java` (definitions and a dispatch branch), `zer0/McpIdentityGate.java` (the
     three tools `Role.EDITOR`); tests `mcp/DriveActionsMcpTest.java` (new, `@Import(FakeGoogleConfig.class)`:
     every C13 acceptance criterion that goes through `/mcp`), `mcp/ToolActionsMcpTest.java` (the hint test
     covers the three tools and `destructiveHint: false`), `zer0/Zer0McpIdentityTest.java` (viewer refused,
     editor and admin allowed, for each Drive tool). **Depends on** the pinned interface above only; it can run in
     parallel with slice a, and compiles once both are in.
- **Gate.** `./mvnw -q verify` against Postgres `tools0_test` (all tests, including the two slices' new ones).
  Live, optional, with a real test tenant's Google grant: create a Doc from markdown, copy it, move the copy, and
  check all three in Drive.
- **How the user tests it.**
  1. On the Sources page, click *Connect Google Drive* again; Google now asks to "see, edit, create and delete"
     Drive files. The folder selection is still there.
  2. `tools/list` (needs only the MCP token, from the Agents page):
     `curl -s localhost:8080/mcp -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' -d
     '{"jsonrpc":"2.0","id":1,"method":"tools/list"}'` lists `drive_create_file`, `drive_copy_file` and
     `drive_move_file` with `readOnlyHint: false`, `destructiveHint: false`.
  3. `tools/call` with an editor's `X-Zer0-Identity` (from Zer0):
     `{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"drive_create_file","arguments":{"kind":"doc",
     "name":"SMA-180 smoke","folder_id":"<a chosen folder id>","text":"# Hello\n\n- one\n- two","text_format":"markdown"}}}`
     returns a `file_id` and a `web_view_link`; opening it shows a heading and a list. Then `drive_copy_file` with
     that `file_id` and `"name":"SMA-180 copy"`, then `drive_move_file` with the copy's id and another folder id.
     Each result's link opens the right file in the right folder. After the sync, `search_docs` for "SMA-180 smoke"
     finds the Doc.
  4. The same `tools/call` with a viewer identity is refused ("You need the editor role…"). Before step 1, on a
     tenant connected earlier, it fails with the "connected read-only" reconnect message.
  Nothing here is a stub; there is no UI change besides Google's consent screen.
