package com.tools0.mcp;

import com.tools0.agent.Agent;
import com.tools0.agent.Agent.AgentRequest;
import com.tools0.agent.Agent.AgentResult;
import com.tools0.agent.Agent.Exchange;
import com.tools0.budget.BudgetService;
import com.tools0.conversation.Conversation;
import com.tools0.conversation.ConversationRepository;
import com.tools0.conversation.InteractionRepository;
import com.tools0.feedback.CorrectionRepository;
import com.tools0.feedback.FeedbackRepository;
import com.tools0.knowledge.Audience;
import com.tools0.knowledge.Document;
import com.tools0.knowledge.KnowledgeSearch;
import com.tools0.knowledge.SearchHit;
import com.tools0.tenant.TenantService;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * The tools tools0 offers over MCP (see spec/mcp.md). Every call is scoped to the tenant of the caller's token.
 * Who will see the answer (the audience) comes from the caller's code, never from a model, and decides which
 * restricted documents are eligible exactly as for Slack.
 */
@Component
public class DocsTools {

    private static final Logger log = LoggerFactory.getLogger(DocsTools.class);
    static final int MAX_QUESTION = 4000;
    static final int MAX_CORRECTION = 4000;
    static final int MAX_MEMBERS = 2000;
    static final int DEFAULT_READ_CHARS = 20_000;
    static final int MAX_READ_CHARS = 100_000;
    /** List and search tools: limit default and maximum (agent standard). */
    static final int DEFAULT_LIMIT = 20;
    static final int MAX_LIMIT = 50;

    /**
     * A tool's outcome: a structured result, or an error message for {@code isError: true}. {@code code}, when set,
     * is a machine-readable reason (e.g. {@code not_found}) sent as {@code structuredContent.error}.
     */
    public record Outcome(Map<String, Object> result, String error, String code) {

        public static Outcome ok(Map<String, Object> result) {
            return new Outcome(result, null, null);
        }

        public static Outcome fail(String error) {
            return new Outcome(null, error, null);
        }

        public static Outcome fail(String code, String error) {
            return new Outcome(null, error, code);
        }
    }

    private final Agent agent;
    private final KnowledgeSearch knowledge;
    private final ConversationRepository conversations;
    private final InteractionRepository interactions;
    private final FeedbackRepository feedback;
    private final CorrectionRepository corrections;
    private final BudgetService budget;
    private final TenantService tenants;
    private final ToolActions actions;
    private final DriveActions driveActions;
    private final GmailActions gmailActions;
    private final com.tools0.stale.StaleDocs staleDocs;
    private final GoogleFileTools googleFiles;
    private final TrackerTools trackers;
    private final GitHubTools github;

    public DocsTools(Agent agent, KnowledgeSearch knowledge, ConversationRepository conversations,
            InteractionRepository interactions, FeedbackRepository feedback, CorrectionRepository corrections,
            BudgetService budget, TenantService tenants, ToolActions actions, DriveActions driveActions,
            GmailActions gmailActions, com.tools0.stale.StaleDocs staleDocs, GoogleFileTools googleFiles,
            TrackerTools trackers, GitHubTools github) {
        this.github = github;
        this.googleFiles = googleFiles;
        this.trackers = trackers;
        this.agent = agent;
        this.knowledge = knowledge;
        this.conversations = conversations;
        this.interactions = interactions;
        this.feedback = feedback;
        this.corrections = corrections;
        this.budget = budget;
        this.tenants = tenants;
        this.actions = actions;
        this.driveActions = driveActions;
        this.gmailActions = gmailActions;
        this.staleDocs = staleDocs;
    }

    // ---- tools/list ----

    public List<Map<String, Object>> definitions() {
        List<Map<String, Object>> all = new ArrayList<>(knowledgeDefinitions());
        all.addAll(actions.definitions());
        all.addAll(driveActions.definitions());
        all.addAll(gmailActions.definitions());
        all.addAll(googleFiles.definitions());
        all.addAll(trackers.definitions());
        all.addAll(github.definitions());
        return all;
    }

    private List<Map<String, Object>> knowledgeDefinitions() {
        Map<String, Object> audience = obj(
                "type", "object",
                "description", "Who will see the result. Set by the calling application, not by a model: every human "
                        + "who can read the reply. Empty or missing means shared knowledge only (as in a public channel).",
                "properties", obj("members", obj("type", "array", "items", obj("type", "object", "properties", obj(
                        "slack_user_id", obj("type", "string"),
                        "email", obj("type", "string")), "required", List.of("slack_user_id")))));
        Map<String, Object> conversation = obj(
                "type", "object",
                "description", "Where the question was asked, so earlier turns of the same thread become history.",
                "properties", obj(
                        "channel_id", obj("type", "string"),
                        "thread_ts", obj("type", "string", "description", "Thread ts; empty string for a whole DM"),
                        "is_dm", obj("type", "boolean"),
                        "channel_private", obj("type", "boolean", "description", "true for DMs and private channels")),
                "required", List.of("channel_id"));
        return List.of(
                tool("ask_docs", "Answer a question from smallTech's documents (Google Drive, Gmail, Grain, Slack "
                                + "history, Linear, Trello, Figma) with verified quotes and links. Says plainly when nothing "
                                + "is found.",
                        obj("question", obj("type", "string"), "audience", audience, "conversation", conversation,
                                "asker_slack_id", obj("type", "string")),
                        List.of("question"), true),
                tool("search_docs", "Keyword search over smallTech's documents. Returns titles, links and snippets, "
                                + "with total (all matches) and truncated (more matched than were returned).",
                        obj("query", obj("type", "string"), "audience", audience,
                                "limit", obj("type", "integer", "minimum", 1, "maximum", MAX_LIMIT,
                                        "default", DEFAULT_LIMIT)),
                        List.of("query"), true),
                tool("read_document", "Read the text of one document found with search_docs.",
                        obj("document_id", obj("type", "integer"), "audience", audience,
                                "max_chars", obj("type", "integer", "minimum", 100, "maximum", MAX_READ_CHARS)),
                        List.of("document_id"), true),
                tool("record_feedback", "Record a thumbs up or down from a person on an answer from ask_docs.",
                        obj("interaction_id", obj("type", "integer"), "slack_user_id", obj("type", "string"),
                                "rating", obj("type", "string", "enum", List.of("up", "down"))),
                        List.of("interaction_id", "slack_user_id", "rating"), false),
                tool("submit_correction", "Send a person's correction of an answer to the review queue. Only "
                                + "corrections an admin approves change future answers.",
                        obj("interaction_id", obj("type", "integer"), "author_slack_id", obj("type", "string"),
                                "author_name", obj("type", "string"), "correction", obj("type", "string")),
                        List.of("interaction_id", "author_slack_id", "correction"), false));
    }

    /** A tool definition. {@code readOnly}: MCP's readOnlyHint; a tool that changes something is not read-only. */
    static Map<String, Object> tool(String name, String description, Map<String, Object> properties,
            List<String> required, boolean readOnly) {
        return obj("name", name, "description", description,
                "inputSchema", obj("type", "object", "properties", properties, "required", required),
                "annotations", readOnly ? obj("readOnlyHint", true)
                        : obj("readOnlyHint", false, "destructiveHint", false, "idempotentHint", false));
    }

    // ---- tools/call ----

    public Outcome call(long tenantId, String name, JsonObject args) {
        return call(tenantId, name, args, null);
    }

    /** {@code who} is the verified Zer0 caller (null when unknown); the tools that act as a person use it. */
    public Outcome call(long tenantId, String name, JsonObject args, com.tools0.zer0.Zer0Tokens.Identity who) {
        try {
            return switch (name == null ? "" : name) {
                case "ask_docs" -> ask(tenantId, args);
                case "search_docs" -> search(tenantId, args);
                case "read_document" -> read(tenantId, args);
                case "record_feedback" -> feedback(tenantId, args);
                case "submit_correction" -> correction(tenantId, args);
                default -> ToolActions.NAMES.contains(name) ? actions.call(tenantId, name, args, who)
                        : DriveActions.NAMES.contains(name) ? driveActions.call(tenantId, name, args, who)
                        : GmailActions.NAMES.contains(name) ? gmailActions.call(tenantId, name, args, who)
                        : GoogleFileTools.NAMES.contains(name) ? googleFiles.call(tenantId, name, args, who)
                        : TrackerTools.NAMES.contains(name) ? trackers.call(tenantId, name, args, who)
                        : GitHubTools.NAMES.contains(name) ? github.call(tenantId, name, args, who)
                        : Outcome.fail("Unknown tool: " + name);
            };
        } catch (BadArgument e) {
            return Outcome.fail(e.getMessage());
        } catch (RuntimeException e) {
            log.warn("MCP tool {} failed: tenant={} error={}", name, tenantId, e.toString());
            return Outcome.fail("tools0 could not complete " + name + ". Try again.");
        }
    }

    private Outcome ask(long tenantId, JsonObject args) {
        String question = requiredText(args, "question", MAX_QUESTION);
        Audience audience = audience(args);
        String asker = text(args, "asker_slack_id");
        JsonObject where = args.get("conversation") instanceof JsonObject o ? o : null;

        String refusal = refusal(tenantId);
        if (refusal != null) {
            return Outcome.ok(obj("kind", "ERROR", "answer", refusal, "interaction_id", null, "citations", List.of()));
        }
        Conversation conversation;
        if (where != null && text(where, "channel_id") != null) {
            boolean dm = bool(where, "is_dm", false);
            Boolean channelPrivate = where.has("channel_private") ? bool(where, "channel_private", true) : (dm ? Boolean.TRUE : null);
            String threadTs = text(where, "thread_ts");
            conversation = conversations.findOrCreate(tenantId, text(where, "channel_id"),
                    threadTs == null ? "" : threadTs, dm, channelPrivate);
        } else {
            // No conversation given: a fresh one, so this question carries no history and is never public.
            conversation = conversations.findOrCreate(tenantId, "mcp", UUID.randomUUID().toString(), false, Boolean.TRUE);
        }
        List<Exchange> history = conversations.history(tenantId, conversation.id());
        // No conversation id and no requester: an MCP question cannot draft a Linear issue or Trello card.
        AgentResult result = agent.answer(new AgentRequest(tenantId, audience, question, history),
                Agent.ProgressListener.NONE);
        // The log needs a person; an agent that does not say who asked is logged with an empty Slack id.
        long interactionId = interactions.insert(tenantId, conversation.id(), asker == null ? "" : asker, question,
                result, null);

        // Cited documents not changed for a long time: the answer may be out of date (same rule as in Slack).
        List<com.tools0.stale.StaleDocs.Stale> stale = result.kind() == Agent.Kind.ANSWER
                ? staleDocs.staleAmong(tenantId, result.citations()) : List.of();
        if (!stale.isEmpty()) {
            staleDocs.record(tenantId, interactionId, stale);
        }
        Map<Long, java.time.Instant> staleById = new java.util.HashMap<>();
        stale.forEach(x -> staleById.put(x.documentId(), x.modifiedAt()));
        List<Map<String, Object>> citations = new ArrayList<>();
        if (result.citations() != null) {
            result.citations().forEach(c -> {
                Map<String, Object> cite = obj("index", c.index(), "document_id", c.documentId(),
                        "title", c.title(), "url", c.url(), "quote", c.quote());
                if (staleById.containsKey(c.documentId())) {
                    cite.put("last_modified", staleById.get(c.documentId()).toString());
                    cite.put("stale", true);
                }
                citations.add(cite);
            });
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("interaction_id", interactionId);
        out.put("kind", result.kind().name());
        out.put("answer", result.answer());
        out.put("confidence", result.confidence() == null ? null : result.confidence().name());
        out.put("citations", citations);
        out.put("follow_ups", result.followUps() == null ? List.of() : result.followUps());
        out.put("suggested_people", result.suggestedPeople() == null ? List.of() : result.suggestedPeople());
        out.put("used_restricted", result.usedRestricted());
        out.put("cost_usd", result.costUsd());
        java.time.Instant oldest = com.tools0.stale.StaleDocs.oldest(stale);
        if (oldest != null) {
            out.put("stale_warning", "Some of these sources were last changed in "
                    + com.tools0.stale.StaleDocs.month(oldest) + " and may be out of date.");
        }
        if (result.error() != null) {
            out.put("error", "tools0 could not complete this answer.");
        }
        return Outcome.ok(out);
    }

    /** Why a question cannot be answered right now, in words a person can act on; null when it can. */
    private String refusal(long tenantId) {
        if (!tenants.isActive(tenantId)) {
            return "tools0 is switched off for this workspace.";
        }
        if (!agent.available()) {
            return "tools0 has no AI model configured.";
        }
        if (budget.exhausted(tenantId)) {
            return "tools0 has reached this month's spending limit.";
        }
        if (knowledge.count(tenantId) == 0) {
            return "tools0 has no documents yet. Connect a source on its Sources page.";
        }
        return null;
    }

    private Outcome search(long tenantId, JsonObject args) {
        String query = requiredText(args, "query", 500);
        int limit = Math.max(1, Math.min(MAX_LIMIT, integer(args, "limit", DEFAULT_LIMIT)));
        var result = knowledge.search(tenantId, audience(args), query, limit);
        List<Map<String, Object>> hits = new ArrayList<>();
        for (SearchHit h : result.hits()) {
            hits.add(obj("document_id", h.documentId(), "title", h.title(), "source", h.sourceKind(), "url", h.url(),
                    "owner", h.ownerName(), "modified_at", h.modifiedAt() == null ? null : h.modifiedAt().toString(),
                    "snippet", h.snippet()));
        }
        return Outcome.ok(obj("hits", hits, "total", result.total(), "truncated", result.truncated(),
                "broadened", result.broadened()));
    }

    private Outcome read(long tenantId, JsonObject args) {
        long id = integer(args, "document_id", -1);
        if (id <= 0) {
            throw new BadArgument("document_id is required");
        }
        int max = Math.max(100, Math.min(MAX_READ_CHARS, integer(args, "max_chars", DEFAULT_READ_CHARS)));
        Optional<Document> doc = knowledge.findById(tenantId, audience(args), id);
        if (doc.isEmpty()) {
            // Same answer for "does not exist" and "not visible to this audience": no probing for private documents.
            return Outcome.fail("No document " + id + " is available to this audience.");
        }
        Document d = doc.get();
        String body = d.body() == null ? "" : d.body();
        boolean truncated = body.length() > max;
        return Outcome.ok(obj("document_id", d.id(), "title", d.title(), "source", d.sourceKind(), "url", d.url(),
                "text", truncated ? body.substring(0, max) : body, "truncated", truncated));
    }

    private Outcome feedback(long tenantId, JsonObject args) {
        long id = integer(args, "interaction_id", -1);
        String user = requiredText(args, "slack_user_id", 64);
        String rating = requiredText(args, "rating", 10);
        if (interactions.findById(tenantId, id).isEmpty()) {
            return Outcome.fail("No answer " + id + " in this workspace.");
        }
        FeedbackRepository.Rating r = switch (rating.toLowerCase(java.util.Locale.ROOT)) {
            case "up" -> FeedbackRepository.Rating.UP;
            case "down" -> FeedbackRepository.Rating.DOWN;
            default -> throw new BadArgument("rating must be up or down");
        };
        feedback.record(tenantId, id, user, r);
        return Outcome.ok(obj("ok", true));
    }

    private Outcome correction(long tenantId, JsonObject args) {
        long id = integer(args, "interaction_id", -1);
        String author = requiredText(args, "author_slack_id", 64);
        String text = requiredText(args, "correction", MAX_CORRECTION);
        var logged = interactions.findById(tenantId, id);
        if (logged.isEmpty()) {
            return Outcome.fail("No answer " + id + " in this workspace.");
        }
        String name = text(args, "author_name");
        long correctionId = corrections.insertPending(tenantId, id, author, name == null ? author : name,
                logged.get().question(), logged.get().answer(), text, logged.get().dm());
        return Outcome.ok(obj("correction_id", correctionId, "status", "pending"));
    }

    // ---- arguments ----

    static final class BadArgument extends RuntimeException {
        BadArgument(String message) {
            super(message);
        }
    }

    /**
     * Agent standard: a tool refuses arguments it does not declare, so a misspelt or old argument name never silently
     * does something other than what was asked. {@code definitions} are the tools' definitions as from
     * {@link #tool}.
     */
    static void onlyDeclared(List<Map<String, Object>> definitions, String name, JsonObject args) {
        for (Map<String, Object> d : definitions) {
            if (name.equals(d.get("name"))) {
                @SuppressWarnings("unchecked")
                Map<String, Object> properties = (Map<String, Object>) ((Map<String, Object>) d.get("inputSchema"))
                        .get("properties");
                List<String> unknown = args.keySet().stream().filter(k -> !properties.containsKey(k)).sorted().toList();
                if (!unknown.isEmpty()) {
                    throw new BadArgument(name + " does not take " + String.join(", ", unknown) + ". It takes: "
                            + String.join(", ", properties.keySet()) + ".");
                }
                return;
            }
        }
    }

    /** The audience the caller sent: people with a Slack id, at most {@link #MAX_MEMBERS}. Missing: shared only. */
    static Audience audience(JsonObject args) {
        if (!(args.get("audience") instanceof JsonObject a) || !(a.get("members") instanceof JsonArray members)) {
            return Audience.sharedOnly();
        }
        if (members.size() > MAX_MEMBERS) {
            throw new BadArgument("audience has more than " + MAX_MEMBERS + " members");
        }
        Set<Audience.Member> out = new HashSet<>();
        for (JsonElement e : members) {
            if (e instanceof JsonObject m) {
                String id = text(m, "slack_user_id");
                if (id != null && !id.isBlank()) {
                    out.add(new Audience.Member(id, text(m, "email")));
                }
            }
        }
        return new Audience(out);
    }

    static String requiredText(JsonObject o, String field, int max) {
        String value = text(o, field);
        if (value == null || value.isBlank()) {
            throw new BadArgument(field + " is required");
        }
        if (value.length() > max) {
            throw new BadArgument(field + " is longer than " + max + " characters");
        }
        return value.strip();
    }

    static String text(JsonObject o, String field) {
        JsonElement e = o.get(field);
        return e != null && e.isJsonPrimitive() ? e.getAsString() : null;
    }

    private static boolean bool(JsonObject o, String field, boolean fallback) {
        JsonElement e = o.get(field);
        try {
            return e != null && e.isJsonPrimitive() ? e.getAsBoolean() : fallback;
        } catch (RuntimeException ex) {
            return fallback;
        }
    }

    static int integer(JsonObject o, String field, int fallback) {
        JsonElement e = o.get(field);
        try {
            return e != null && e.isJsonPrimitive() ? (int) Math.min(Integer.MAX_VALUE, e.getAsLong()) : fallback;
        } catch (RuntimeException ex) {
            throw new BadArgument(field + " must be a number");
        }
    }

    /** A map from alternating keys and values, keeping order and allowing nulls. */
    static Map<String, Object> obj(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }
}
