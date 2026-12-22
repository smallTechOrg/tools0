# Zer0 identity (contract v1, agent side)

Zer0 is the identity hub: it signs people in with Google, keeps tenants, members and per-agent roles, and signs
tokens. tools0 implements the **agent side** of the Zer0 identity contract v1 exactly: claim names, header,
endpoints and semantics are the contract's. tools0 never stores Zer0's data; it verifies the claims and decides
itself.

Zer0 is the only way in. "Sign in with Google" via Zer0 is the only admin sign-in, and every MCP `tools/call` needs
a valid `X-Zer0-Identity`. There are no switches and no fallback: Sign in with Slack for admins, the operator
password (`TOOLS0_ADMIN_PASSWORD`), the "this machine" shortcut, the per-tenant admin email list and the former
`TOOLS0_LEGACY_LOGIN` / `TOOLS0_REQUIRE_IDENTITY` settings are removed. Hosted mode (an https `TOOLS0_PUBLIC_URL`,
multi-tenant mode, or Slack over HTTP) refuses to start without issuer, client id and secret (`Zer0Startup`).
Locally they may be unset; then nobody can sign in and every tool call is refused.

## Settings

| Variable | Kind | Meaning |
|---|---|---|
| `TOOLS0_ZER0_ISSUER` | variable, required when hosted | Zer0's public base URL, the `iss` of its tokens. Discovery at `{iss}/.well-known/openid-configuration`. |
| `TOOLS0_ZER0_CLIENT_ID` | variable, required when hosted | tools0's OIDC client id at Zer0 (normally `tools0`). |
| `TOOLS0_ZER0_CLIENT_SECRET` | **secret**, required when hosted | tools0's OIDC client secret. |
| `TOOLS0_ZER0_TENANT` | variable, optional | A Zer0 tenant slug sent to Zer0 as `tenant=` at sign-in; when set, only that Zer0 tenant may sign in to the admin pages. |
| `TOOLS0_ZER0_TENANT_MAP` | variable, optional | `zer0slug:tools0slug,...` for Zer0 tenants whose slug differs from the tools0 tenant's slug. Unlisted slugs map to the same slug. |

Bound in `Zer0Properties` (`tools0.zer0.*`, `application.yml`), kept apart from `Tools0Properties` like
`HostedProperties`.

## Token verification (`Zer0Issuer`, `Zer0Tokens`)

- Discovery is fetched from the issuer and must name the same issuer. Its `jwks_uri` gives the keys, cached for an
  hour. A token whose `kid` is not in the cached JWKS makes tools0 fetch the JWKS once more (at most every 10 s, so
  forged kids cannot make it hammer Zer0), then the key is used or the token refused.
- Accepted: `alg` = `RS256` only, a valid signature, `iss` = the configured issuer (trailing slashes ignored),
  `aud` equal to (or a list containing) the expected audience, `exp` not past and `iat` not in the future with 60 s
  of skew, a non-empty `sub` and a `tenant` that is a slug.
- Identity header: `aud` = `tools0`, `typ` = `zer0-identity`, `exp - iat` ≤ 300 s.
- ID token: `aud` = the client id, `nonce` = the one tools0 sent, `email_verified` not false, `exp - iat` ≤ 10 min.
- Tokens, codes and the client secret are never logged. Logs carry `sub`, `tenant`, tool and decision.

## A. MCP calls (`McpIdentityGate`)

Zer0 keeps sending the per-tenant MCP bearer token (service authentication, unchanged; it pins the tools0
tenant) and adds `X-Zer0-Identity`. On every `tools/call`:

1. No header: refused ("tools0 needs to know who is asking").
2. Header present: verified as above. Then the claim `tenant`, mapped through `TOOLS0_ZER0_TENANT_MAP`, must equal
   the slug of the MCP token's tenant. A person from another tenant, or a tenant tools0 does not know, is refused.
3. Role per tool (`viewer < editor < admin`, the highest role in `roles` counts):
   - `viewer`+: `ask_docs`, `search_docs`, `read_document`, `record_feedback`, `submit_correction`,
     `linear_list_teams`, `trello_list_boards`. Feedback and corrections are code-only calls Zer0 makes for the same
     person, so they need no more than reading.
   - `editor`+: `linear_create_issue`, `drive_create_file`, `drive_copy_file`,
     `drive_move_file`, `gmail_save_attachment_to_drive`, `comment_google_doc`, `linear_update_issue`,
     `linear_comment` (they create or change something outside tools0; `McpIdentityGate.REQUIRED`).
   - Trello (SMA-219): `trello_create_card`, `trello_update_card` and `trello_comment` need only `viewer`+ at tools0.
     Trello is borrowed from Zer0 with scope `trello:write`, and Zer0 decides who may have it (its editor role and
     the tools0 → trello agent link); its refusal is the tool error word for word. The read tools `open_google_file`, `drive_list_folder`, `linear_get_issue` and
     `trello_get_card` need `viewer`+. Any tool not
     listed as `editor`+ needs `viewer`+.
   The identity's verified `email` is also who the Drive write tools act as when the tenant has set up Workspace
   delegation and the email is on its verified domain (C14); otherwise they use the connected Google account. The Gmail
   attachment tools (C15) read the mailbox of exactly that email and no other.
4. A refusal is a tool result with `isError: true` and a plain reason ("You don't have access to tools0. Ask a Zer0
   admin."), never a JSON-RPC error. `initialize`, `ping` and `tools/list` are not filtered.

Identity decides **who may use tools0**. Which documents an answer may use is still decided only by the
`audience` the caller sends (spec/mcp.md), exactly as before: an admin identity with no audience still gets
shared knowledge only.

## B. Admin sign-in ("Sign in with Google" via Zer0)

`/admin/login` shows **Sign in with Google** and nothing else (without the Zer0 settings it says sign-in is not
enabled). A signed-out browser asking for an admin page is sent there; other clients get 401.

1. `GET /auth/zer0/login` (`Zer0LoginController`): random `state`, `nonce` and PKCE `code_verifier` (256 bits each)
   are kept in the server-side session with the time; the browser goes to Zer0's `authorization_endpoint` with
   `response_type=code`, `client_id`, `redirect_uri`, `scope=openid email profile`, `state`, `nonce`,
   `code_challenge` (S256), `code_challenge_method=S256` and `tenant` when `TOOLS0_ZER0_TENANT` is set.
2. `GET /auth/zer0/callback`: the pending values are removed whatever happens (single use); the `state` must match
   and be under 10 minutes old (else 400). `error` or no `code`: "cancelled". The code is exchanged at the
   `token_endpoint` (client_secret_basic, `grant_type=authorization_code`, `code`, `redirect_uri`,
   `code_verifier`); a failure is 502. The `id_token` is verified (above, with the nonce); a failure is 400.
3. The claim `tenant` maps to a tools0 tenant (`TOOLS0_ZER0_TENANT_MAP`, else the same slug); none: 403.
   **Admin = Zer0 role `admin` for tools0 in that tenant**; viewer or editor: 403 "You don't have admin access to
   tools0. Ask a Zer0 admin."
4. tools0's own session starts: a new session id, `AdminPrincipal(tenantId, name, email, zer0Subject = sub)` in
   `Zer0AdminSessions`, 8 hours idle, 12 hours absolute. Sign out (`POST /admin/logout`) ends this session only;
   "sign out everywhere" is Zer0's `/logout`. A suspended tenant's admins see only the suspended page.

Roles are checked at sign-in. A role removed in Zer0 takes effect at the next sign-in (at most 12 hours).

**Who is an admin is decided in Zer0 only.** Zer0's tenant owners grant the tools0 `admin` role, which covers
bootstrap. The column `tenant.admin_emails` is no longer read or written (left in place, no destructive migration).
The Model page (which applies to every tenant) is editable only in a single-company deployment; in multi-tenant
mode nobody can change it from the admin pages. When the deployment sets the model (`TOOLS0_LLM_*`), nobody can
change it there either; the page shows the endpoint and model read-only.

`AdminGuard` accepts only a `Zer0AdminSessions` session. `/admin/login` is outside the guard; `/auth/zer0/*` is
outside `/admin`. In a single-company deployment the status page `/` needs the same sign-in. Hosted, `/health`
says only UP.

**Register at Zer0** the redirect URI `<TOOLS0_PUBLIC_URL>/auth/zer0/callback`, for the hosted service
`https://tools0.smalltech.in/auth/zer0/callback`.

## Tests

`src/test/java/com/tools0/zer0`: a local fake Zer0 (`FakeZer0`: RSA keys generated in the test, discovery, JWKS and
a token endpoint that checks client_secret_basic, the redirect URI and the PKCE verifier on a loopback HTTP
server). Covered: valid token; wrong `aud`; wrong `iss`; expired (and 60 s skew); bad signature; unknown `kid`
(refetch once, rate limited); wrong `typ`; wrong `tenant` and a tenant different from the MCP token's; missing
role; viewer vs editor (including each Drive write tool); header missing (always refused); audience filtering unchanged; and for
the sign-in: authorize parameters, state mismatch/missing/reuse, nonce mismatch, PKCE (a code bound to another
challenge fails), code exchange failure, cancel, wrong aud/iss/expired/forged ID token, non-admin roles, unknown
tenant, no other credential (Basic password, loopback, Slack paths) opening the admin pages. `Zer0StartupTest`
checks that hosted mode refuses to start without the Zer0 settings. Other admin page tests start from the session a
Zer0 sign-in leaves (`TestAdmin`, `AutoAdminSignIn`).

Not verified against the real Zer0 (it is being built in parallel): the exact error bodies of its token endpoint,
and whether it sends `aud` as a string or a list (both are accepted).
