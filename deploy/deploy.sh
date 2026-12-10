#!/usr/bin/env bash
# tools0 hosted deploy: Cloud Run service `tools0` (scale to zero, Slack events over HTTP), two Cloud Run Jobs
# (`tools0-sync`, `tools0-digest`) triggered by Cloud Scheduler, a database role on the EXISTING Cloud SQL instance.
#
#   deploy/deploy.sh                 DRY RUN (default): prints every command, executes nothing, touches no cloud resource
#   deploy/deploy.sh --apply         runs them (after the printed plan has been reviewed)
#   deploy/deploy.sh --step deploy   only one step (repeatable): wif | db-user | deploy | jobs | scheduler | verify | domain
#   deploy/deploy.sh rollback [REVISION]   print (or with --apply run) the traffic switch back to a revision
#
# Default steps: db-user deploy jobs scheduler verify. `wif` (one-time GitHub Actions trust) and `domain` (custom
# domain mapping) only run when asked for with --step.
#
# The service and both jobs run as their own service account $SA (tools0-run; it can read only tools0's secrets and
# start tools0-sync), never as the default compute account.
# Secrets live in Secret Manager (project $PROJECT) and reach Cloud Run as `--set-secrets NAME=secret:latest`, so a
# deploy never sees their values. Rotate one: add a new version of the secret, then deploy again (service and jobs).
#   TOOLS0_LLM_API_KEY=tools0-router0-api-key      TOOLS0_SLACK_BOT_TOKEN=tools0-slack-bot-token
#   TOOLS0_ENCRYPTION_KEY=tools0-encryption-key        TOOLS0_DATABASE_PASSWORD=tools0-database-password
#   TOOLS0_GOOGLE_OAUTH_CLIENT_SECRET=tools0-google-oauth-client-secret
#   TOOLS0_ZER0_CLIENT_SECRET=tools0-zer0-client-secret TOOLS0_CRON_TOKEN=tools0-cron-token
# With --apply the deploy checks that each secret exists (by name only; values are never read or printed).
# Optional secrets, attached only when the secret has an enabled version (checked with --apply from version metadata;
# values are never read; a dry run cannot know and says so):
#   TOOLS0_ENCRYPTION_KEY_PREVIOUS=tools0-encryption-key-previous  (only during a key rotation; README "Rotating
#   TOOLS0_ENCRYPTION_KEY")
#   TOOLS0_MCP_TOKEN=tools0-mcp-token  (the bearer token Zer0 calls /mcp with; same value as Zer0's
#   zer0-mcp-token-tools0. Per-tenant tokens in the database keep working besides it)
# Workspace delegation (README "Google Workspace access") needs no secret: tools0's service account is keyless. Set the plain
# env vars TOOLS0_GOOGLE_DELEGATION_SERVICE_ACCOUNT (its email) and TOOLS0_GOOGLE_DELEGATION_CLIENT_ID (its numeric ID).
# Deleting the secret (or disabling its versions) and deploying again removes the env var: --set-secrets replaces the set.
# Everything else is a plain environment variable taken from THIS process's environment (GitHub Actions fills it from
# the `production` environment's variables; see README "Deploying to Cloud Run"). Those values are written to a
# private temporary file for `--env-vars-file` and are never printed. This script never reads or prints a .env file.
# Required (apply only): TOOLS0_GOOGLE_OAUTH_CLIENT_ID TOOLS0_ZER0_ISSUER TOOLS0_ZER0_CLIENT_ID (Zer0 is the only admin
#   sign-in and every MCP tool call needs a Zer0 identity; the app refuses to start without them), and
#   TOOLS0_LLM_BASE_URL TOOLS0_LLM_MODEL (the model: router0, with TOOLS0_LLM_API_KEY; README "Model set by the
#   deployment"; there is no Anthropic key in the hosted deployment)
# Optional (skipped when empty): TOOLS0_TENANT_SLUG TOOLS0_TENANT_NAME TOOLS0_MONTHLY_BUDGET_USD
#   TOOLS0_SLACK_HISTORY_DAYS TOOLS0_GRAIN_HISTORY_DAYS TOOLS0_GMAIL_HISTORY_DAYS
#   TOOLS0_PROACTIVE_MAX_PER_HOUR TOOLS0_STALE_DAYS TOOLS0_AGENT_MAX_STEPS TOOLS0_NEW_TENANT_BUDGET_USD TOOLS0_TIMEZONE
#   TOOLS0_DB_POOL_MAX TOOLS0_LLM_INPUT_PRICE TOOLS0_LLM_OUTPUT_PRICE
#   Zer0 identity (spec/zer0-identity.md): TOOLS0_ZER0_TENANT TOOLS0_ZER0_TENANT_MAP (variables)
# Creates ONLY: Cloud Run service tools0, Cloud Run Jobs tools0-sync and tools0-digest, Cloud Scheduler jobs tools0-sync
# and tools0-digest, role tools0_app on ai-agent-db, WIF provider tools0-github, the domain mapping. The database
# `tools0` itself is created by the app at first boot (TOOLS0_AUTO_CREATE_DATABASE=true).
set -euo pipefail

PROJECT="${PROJECT:-ai-agent-boilerplate0}"
PROJECT_NUMBER="${PROJECT_NUMBER:-870371939888}"
REGION="${REGION:-us-central1}"
INSTANCE="${INSTANCE:-ai-agent-db}"
DB_HOST="${DB_HOST:-10.110.112.7}"                       # ai-agent-db private IP (Direct VPC egress, like the sibling services)
SA="${SA:-tools0-run@ai-agent-boilerplate0.iam.gserviceaccount.com}"   # runtime identity of the service and both jobs
SCHEDULER_SA="${SCHEDULER_SA:-870371939888-compute@developer.gserviceaccount.com}"  # Cloud Scheduler's caller (as in infra)
DEPLOYER_SA="${DEPLOYER_SA:-zer0-deployer@ai-agent-boilerplate0.iam.gserviceaccount.com}"
GITHUB_REPO="${GITHUB_REPO:-smallTechOrg/tools0}"
SERVICE="${SERVICE:-tools0}"
SYNC_JOB="${SYNC_JOB:-tools0-sync}"
DIGEST_JOB="${DIGEST_JOB:-tools0-digest}"
DB_NAME="${DB_NAME:-tools0}"
DB_USER="${DB_USER:-tools0_app}"
DOMAIN="${DOMAIN:-tools0.smalltech.in}"
PUBLIC_URL="${PUBLIC_URL:-${TOOLS0_PUBLIC_URL:-https://tools0.smalltech.in}}"          # what Slack and browsers use
SERVICE_URL="${SERVICE_URL:-https://tools0.smalltech.in}"  # the public domain; the Cloud Run run.app URL is turned off
SYNC_SCHEDULE="${SYNC_SCHEDULE:-*/15 * * * *}"
DIGEST_SCHEDULE="${DIGEST_SCHEDULE:-0 9 * * 1}"          # Monday 09:00 (Cloud Scheduler uses 5-field cron)
SCHEDULE_TZ="${SCHEDULE_TZ:-${TOOLS0_TIMEZONE:-UTC}}"
# The deployed commit, shown by /health (TOOLS0_VERSION). The workflow checks out exactly the commit it deploys.
VERSION="${TOOLS0_VERSION:-$(git -C "$(dirname "$0")/.." rev-parse --short=7 HEAD 2>/dev/null || echo dev)}"

cd "$(dirname "$0")/.."    # the repo root: `--source .` and the ignore-file checks need it

APPLY=0
STEPS=()
ACTION="deploy"
ROLLBACK_REV=""
while [ $# -gt 0 ]; do
  case "$1" in
    --apply) APPLY=1 ;;
    --step) shift; STEPS+=("${1:?--step needs a name}") ;;
    rollback) ACTION="rollback"; if [ $# -gt 1 ] && [[ "$2" != --* ]]; then shift; ROLLBACK_REV="$1"; fi ;;
    -h|--help) sed -n '2,13p' "$0"; exit 0 ;;
    *) echo "unknown argument: $1" >&2; exit 2 ;;
  esac
  shift
done
[ ${#STEPS[@]} -eq 0 ] && STEPS=(db-user deploy jobs scheduler verify)

if [ "$APPLY" -eq 1 ]; then echo "# MODE: APPLY (executing)"; else echo "# MODE: DRY RUN (nothing is executed; pass --apply to run)"; fi
echo "# project=$PROJECT region=$REGION instance=$INSTANCE service=$SERVICE db=$DB_NAME role=$DB_USER public_url=$PUBLIC_URL"

run() {  # print the command exactly as it will run; execute it only with --apply
  echo "\$ $*"
  if [ "$APPLY" -eq 1 ]; then eval "$*"; fi
}
note() { echo "# $*"; }

# Secret Manager: env NAME=secret name (always version latest). The same set for the service and both jobs.
SECRET_ENV=(TOOLS0_LLM_API_KEY=tools0-router0-api-key TOOLS0_SLACK_BOT_TOKEN=tools0-slack-bot-token
  TOOLS0_ENCRYPTION_KEY=tools0-encryption-key TOOLS0_DATABASE_PASSWORD=tools0-database-password
  TOOLS0_GOOGLE_OAUTH_CLIENT_SECRET=tools0-google-oauth-client-secret TOOLS0_ZER0_CLIENT_SECRET=tools0-zer0-client-secret
  TOOLS0_CRON_TOKEN=tools0-cron-token)
# Attached only when the secret exists in Secret Manager (see resolve_optional_secrets).
OPTIONAL_SECRET_ENV=(TOOLS0_ENCRYPTION_KEY_PREVIOUS=tools0-encryption-key-previous
  TOOLS0_SLACK_SIGNING_SECRET=tools0-slack-signing-secret TOOLS0_MCP_TOKEN=tools0-mcp-token)
ATTACHED_SECRET_ENV=("${SECRET_ENV[@]}")
build_set_secrets() {
  SET_SECRETS="$(for p in "${ATTACHED_SECRET_ENV[@]}"; do printf '%s:latest,' "$p"; done)"; SET_SECRETS="${SET_SECRETS%,}"
}
build_set_secrets
REQUIRED_ENV=(TOOLS0_GOOGLE_OAUTH_CLIENT_ID TOOLS0_ZER0_ISSUER TOOLS0_ZER0_CLIENT_ID TOOLS0_LLM_BASE_URL TOOLS0_LLM_MODEL)
OPTIONAL_ENV=(TOOLS0_TENANT_SLUG TOOLS0_TENANT_NAME TOOLS0_MONTHLY_BUDGET_USD
  TOOLS0_SLACK_HISTORY_DAYS TOOLS0_GRAIN_HISTORY_DAYS TOOLS0_GMAIL_HISTORY_DAYS TOOLS0_PROACTIVE_MAX_PER_HOUR
  TOOLS0_STALE_DAYS TOOLS0_AGENT_MAX_STEPS TOOLS0_NEW_TENANT_BUDGET_USD TOOLS0_TIMEZONE TOOLS0_DB_POOL_MAX
  TOOLS0_LLM_INPUT_PRICE TOOLS0_LLM_OUTPUT_PRICE
  TOOLS0_ZER0_TENANT TOOLS0_ZER0_TENANT_MAP
  TOOLS0_GOOGLE_DELEGATION_SERVICE_ACCOUNT TOOLS0_GOOGLE_DELEGATION_CLIENT_ID)
# Not secret, fixed by this script (same values for the service and both jobs).
FIXED_ENV=("TOOLS0_DATABASE_URL=jdbc:postgresql://$DB_HOST:5432/$DB_NAME?sslmode=require"
  "TOOLS0_DATABASE_USER=$DB_USER" "TOOLS0_AUTO_CREATE_DATABASE=true" "TOOLS0_PUBLIC_URL=$PUBLIC_URL"
  "TOOLS0_SLACK_TRANSPORT=http" "TOOLS0_INTERNAL_SCHEDULER=false" "TOOLS0_DRIVE_SYNC_ON_STARTUP=false"
  "TOOLS0_SYNC_JOB_NAME=$SYNC_JOB" "TOOLS0_GCP_PROJECT=$PROJECT" "TOOLS0_GCP_REGION=$REGION"
  "TOOLS0_VERSION=$VERSION")
# Defaults for optional values that are not set at all.
DEFAULT_ENV=("TOOLS0_TENANT_SLUG=smalltech" "TOOLS0_TENANT_NAME=smallTech" "TOOLS0_MONTHLY_BUDGET_USD=100"
  "TOOLS0_DB_POOL_MAX=5"
  # tools0's keyless Workspace delegation service account (infra: no key, tools0-run has Token Creator on it).
  "TOOLS0_GOOGLE_DELEGATION_SERVICE_ACCOUNT=tools0-workspace@ai-agent-boilerplate0.iam.gserviceaccount.com"
  "TOOLS0_GOOGLE_DELEGATION_CLIENT_ID=102572321516504592870")

ENVFILE="<env-file>"
make_env_file() {  # apply only: a 0600 JSON file of NAME->value read from the environment; deleted on exit
  local missing=() v
  for v in "${REQUIRED_ENV[@]}"; do [ -n "${!v:-}" ] || missing+=("$v"); done
  if [ ${#missing[@]} -gt 0 ]; then echo "ERROR: set these environment variables first: ${missing[*]}" >&2; exit 1; fi
  ENVFILE="$(mktemp)"; chmod 600 "$ENVFILE"; trap 'rm -f "$ENVFILE"' EXIT
  python3 -I - "$ENVFILE" "${#DEFAULT_ENV[@]}" "${DEFAULT_ENV[@]}" "${FIXED_ENV[@]}" <<'PY'
import json, os, sys
out, ndefaults, pairs = sys.argv[1], int(sys.argv[2]), sys.argv[3:]
env = {}
for pair in pairs[:ndefaults]:
    k, v = pair.split("=", 1); env[k] = v
names = os.environ.get("REQUIRED_NAMES", "").split() + os.environ.get("OPTIONAL_NAMES", "").split()
# Plain env values are visible to anyone who can read the service; credentials belong in Secret Manager.
bad = [k for k in names if any(w in k for w in ("SECRET", "PASSWORD", "TOKEN", "API_KEY", "ENCRYPTION_KEY", "PRIVATE_KEY"))]
if bad:
    sys.exit("ERROR: credential-like names in the plain env list (move them to SECRET_ENV): " + " ".join(bad))
for k in names:
    if os.environ.get(k, ""):
        env[k] = os.environ[k]
for pair in pairs[ndefaults:]:
    k, v = pair.split("=", 1); env[k] = v
json.dump(env, open(out, "w"))
PY
}
check_secrets() {  # apply only: every Secret Manager secret must exist (metadata only; values are never read)
  local missing=() p
  for p in "${SECRET_ENV[@]}"; do
    gcloud secrets describe "${p#*=}" --project "$PROJECT" --format='value(name)' >/dev/null 2>&1 || missing+=("${p#*=}")
  done
  if [ ${#missing[@]} -gt 0 ]; then
    echo "ERROR: Secret Manager secrets missing (or not visible to this account) in $PROJECT: ${missing[*]}" >&2; exit 1
  fi
  note "ok: all ${#SECRET_ENV[@]} Secret Manager secrets exist"
}
resolve_optional_secrets() {  # attach each optional secret that has an enabled version (metadata only; values are never read)
  local p
  ATTACHED_SECRET_ENV=("${SECRET_ENV[@]}")
  for p in "${OPTIONAL_SECRET_ENV[@]}"; do
    if [ "$APPLY" -ne 1 ]; then
      note "optional secret ${p#*=} (${p%%=*}): attached only if it has an enabled version; a dry run does not check, so the command below omits it"
    elif [ -n "$(gcloud secrets versions list "${p#*=}" --project "$PROJECT" --filter='state=ENABLED' --limit 1 --format='value(name)' 2>/dev/null)" ]; then
      ATTACHED_SECRET_ENV+=("$p"); note "optional secret ${p#*=} has an enabled version: attaching it as ${p%%=*}"
    else
      note "optional secret ${p#*=} is missing or has no enabled version: ${p%%=*} is not set"
    fi
  done
  build_set_secrets
}
describe_env() {
  note "runtime service account: $SA"
  note "secrets from Secret Manager (env name=secret, version latest): ${SECRET_ENV[*]}"
  note "optional secrets (attached only when they have an enabled version): ${OPTIONAL_SECRET_ENV[*]}"
  note "env vars (names only; values come from this process's environment and are never printed):"
  note "  from environment, required: ${REQUIRED_ENV[*]}"
  note "  from environment, optional (skipped when empty): ${OPTIONAL_ENV[*]}"
  note "  fixed by this script: ${FIXED_ENV[*]%%=*}"
}

step_wif() {
  note "step: wif (one-time; run by someone allowed to administer IAM, not by the workflow): lets GitHub Actions of $GITHUB_REPO deploy without a key"
  run "gcloud iam workload-identity-pools providers describe tools0-github --workload-identity-pool github --location global --project $PROJECT >/dev/null 2>&1 || gcloud iam workload-identity-pools providers create-oidc tools0-github --workload-identity-pool github --location global --project $PROJECT --display-name 'tools0 GitHub Actions' --issuer-uri https://token.actions.githubusercontent.com --attribute-mapping 'google.subject=assertion.sub,attribute.repository=assertion.repository,attribute.ref=assertion.ref' --attribute-condition \"assertion.repository=='$GITHUB_REPO' && assertion.ref in ['refs/heads/main','refs/heads/rename/tools0']\""
  run "gcloud iam service-accounts add-iam-policy-binding $DEPLOYER_SA --project $PROJECT --role roles/iam.workloadIdentityUser --member 'principalSet://iam.googleapis.com/projects/$PROJECT_NUMBER/locations/global/workloadIdentityPools/github/attribute.repository/$GITHUB_REPO' >/dev/null"
}

step_db_user() {
  note "step: db-user (role only; the app creates database '$DB_NAME' itself on first boot and so owns it)"
  note "the password is the latest version of Secret Manager secret tools0-database-password (needs secretAccessor on it,"
  note "so run this by hand as an admin, not from the workflow); it is read into a shell variable and never printed"
  run "DBPW=\"\$(gcloud secrets versions access latest --secret tools0-database-password --project $PROJECT)\" && if gcloud sql users list --instance $INSTANCE --project $PROJECT --format='value(name)' | grep -qx $DB_USER; then gcloud sql users set-password $DB_USER --instance $INSTANCE --project $PROJECT --password \"\$DBPW\"; else gcloud sql users create $DB_USER --instance $INSTANCE --project $PROJECT --password \"\$DBPW\"; fi; unset DBPW"
}

step_deploy() {
  note "step: deploy (Cloud Build from ./Dockerfile into Artifact Registry repo cloud-run-source-deploy, then Cloud Run)"
  note "scale to zero (min 0, max 1), request-based CPU: the first request after idle starts a container (~10 s cold start)"
  note "Slack events arrive over HTTP at $PUBLIC_URL/slack/events and $PUBLIC_URL/slack/interactions (Socket Mode is OFF in the Slack app)"
  note "upload check: .env must be excluded from the Cloud Build upload (.gcloudignore) and from the image build context (.dockerignore)"
  for f in .gcloudignore .dockerignore; do
    if grep -qxF '.env' "$f" && grep -qxF '.env.*' "$f"; then
      note "ok: $f excludes .env and .env.*"
    else
      echo "ERROR: $f does not exclude .env / .env.*; refusing to continue" >&2; exit 1
    fi
  done
  describe_env
  if [ "$APPLY" -eq 1 ]; then make_env_file; check_secrets; fi
  resolve_optional_secrets
  note "Direct VPC egress to the private Cloud SQL IP, same as the sibling services: --network/--subnet default, private-ranges-only"
  note "startup probe: /health, up to 18 x 10 s = 3 minutes (first boot creates the database and runs the migrations)."
  note "   If this gcloud version rejects --startup-probe, use 'gcloud beta run deploy'; Cloud Run's default TCP probe (up to 240 s) also works."
  run "gcloud run deploy $SERVICE --project $PROJECT --region $REGION --source . \\
    --service-account $SA \\
    --allow-unauthenticated --no-default-url --port 8080 \\
    --min-instances 0 --max-instances 1 --timeout 300 --concurrency 20 --cpu 1 --memory 1Gi --cpu-boost \\
    --network default --subnet default --vpc-egress private-ranges-only \\
    --startup-probe 'httpGet.path=/health,httpGet.port=8080,initialDelaySeconds=10,periodSeconds=10,timeoutSeconds=5,failureThreshold=18' \\
    --env-vars-file \"\$ENVFILE\" \\
    --set-secrets '$SET_SECRETS'"
}

step_jobs() {
  note "step: jobs (Cloud Run Jobs from the SAME image the service runs; same env, same Direct VPC egress)"
  note "$SYNC_JOB runs '--tools0.job=sync'; $DIGEST_JOB runs '--tools0.job=digest'"
  describe_env
  if [ "$APPLY" -eq 1 ]; then make_env_file; check_secrets; fi
  resolve_optional_secrets
  local name arg
  for pair in "$SYNC_JOB:sync" "$DIGEST_JOB:digest"; do
    name="${pair%%:*}"; arg="${pair##*:}"
    run "gcloud run jobs deploy $name --project $PROJECT --region $REGION \\
    --image \"\$(gcloud run services describe $SERVICE --project $PROJECT --region $REGION --format='value(spec.template.spec.containers[0].image)')\" \\
    --args=--tools0.job=$arg \\
    --service-account $SA --cpu 1 --memory 1Gi --tasks 1 --max-retries 0 --task-timeout 3600 \\
    --network default --subnet default --vpc-egress private-ranges-only \\
    --env-vars-file \"\$ENVFILE\" \\
    --set-secrets '$SET_SECRETS'"
    run "gcloud run jobs add-iam-policy-binding $name --project $PROJECT --region $REGION --member=serviceAccount:$SCHEDULER_SA --role=roles/run.invoker >/dev/null"
  done
  note "the service (as $SA) starts $SYNC_JOB with per-run arguments (Sync now); that needs run.jobs.runWithOverrides, which run.invoker lacks"
  run "gcloud run jobs add-iam-policy-binding $SYNC_JOB --project $PROJECT --region $REGION --member=serviceAccount:$SA --role=roles/run.developer >/dev/null"
}

step_scheduler() {
  note "step: scheduler (Cloud Scheduler calls the Cloud Run Admin API 'run' method as $SCHEDULER_SA; create-or-update)"
  run "gcloud services enable run.googleapis.com cloudscheduler.googleapis.com --project $PROJECT"
  local name schedule
  for pair in "$SYNC_JOB|$SYNC_SCHEDULE" "$DIGEST_JOB|$DIGEST_SCHEDULE"; do
    name="${pair%%|*}"; schedule="${pair#*|}"
    # run.googleapis.com is a Google API, so Scheduler authenticates with an OAuth access token of the service account.
    run "if gcloud scheduler jobs describe $name --location $REGION --project $PROJECT >/dev/null 2>&1; then VERB=update; else VERB=create; fi; gcloud scheduler jobs \$VERB http $name --location $REGION --project $PROJECT --schedule '$schedule' --time-zone '$SCHEDULE_TZ' --uri 'https://run.googleapis.com/v2/projects/$PROJECT/locations/$REGION/jobs/$name:run' --http-method POST --oauth-service-account-email $SCHEDULER_SA --attempt-deadline 180s"
  done
}

step_verify() {
  note "step: verify (read-only)"
  run "gcloud run services describe $SERVICE --project $PROJECT --region $REGION --format='value(status.url)'"
  run "curl -fsS -m 60 $SERVICE_URL/health"
  note "expect exactly {\"status\":\"UP\"}; the first call after idle can take ~10 s (cold start)"
  note "the status page / and /admin need Sign in with Google via Zer0 (tools0 role admin); register $PUBLIC_URL/auth/zer0/callback at Zer0"
  run "gcloud scheduler jobs list --location $REGION --project $PROJECT --format='table(name.basename(),schedule,state)'"
  note "Slack app: Request URLs $PUBLIC_URL/slack/events and $PUBLIC_URL/slack/interactions (see README)"
  note "register $PUBLIC_URL/admin/sources/google/callback as an authorised redirect URI on the Google OAuth client"
  note "do NOT start the laptop tools0 against the Slack app again; data is not migrated: connect Google Drive again on $PUBLIC_URL/admin/sources"
}

step_domain() {
  note "step: domain (optional, only with --step domain): map $DOMAIN to the service (same as sales0.smalltech.in)"
  run "gcloud beta run domain-mappings describe --domain $DOMAIN --region $REGION --project $PROJECT >/dev/null 2>&1 || gcloud beta run domain-mappings create --service $SERVICE --domain $DOMAIN --region $REGION --project $PROJECT"
  note "then add this DNS record at the DNS provider of ${DOMAIN#*.}:   CNAME   ${DOMAIN%%.*}   ->   ghs.googlehosted.com."
  note "(the sibling sales0.smalltech.in uses exactly that record; confirm with:"
  note " gcloud beta run domain-mappings describe --domain $DOMAIN --region $REGION --project $PROJECT --format='value(status.resourceRecords)')"
  note "the certificate is issued automatically a few minutes after DNS resolves (the run.app URL is off, so the service is reachable only once it is)"
}

step_rollback() {
  if [ -z "$ROLLBACK_REV" ]; then
    note "rollback: list revisions, then re-run with 'rollback <REVISION>'"
    run "gcloud run revisions list --service $SERVICE --project $PROJECT --region $REGION --limit 5"
  else
    note "rollback: send 100% of traffic to $ROLLBACK_REV (the database is NOT rolled back; migrations only move forward; the jobs keep their image until 'deploy.sh --step jobs')"
    run "gcloud run services update-traffic $SERVICE --project $PROJECT --region $REGION --to-revisions $ROLLBACK_REV=100"
  fi
}

export REQUIRED_NAMES="${REQUIRED_ENV[*]}" OPTIONAL_NAMES="${OPTIONAL_ENV[*]}"
if [ "$ACTION" = "rollback" ]; then step_rollback; exit 0; fi
for s in "${STEPS[@]}"; do
  case "$s" in
    wif) step_wif ;;
    db-user) step_db_user ;;
    deploy) step_deploy ;;
    jobs) step_jobs ;;
    scheduler) step_scheduler ;;
    verify) step_verify ;;
    domain) step_domain ;;
    *) echo "unknown step: $s" >&2; exit 2 ;;
  esac
done
note "done"
