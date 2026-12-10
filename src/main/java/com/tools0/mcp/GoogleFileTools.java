package com.tools0.mcp;

import com.google.gson.JsonObject;
import com.tools0.source.SourceAccessException;
import com.tools0.source.drive.DriveClient;
import com.tools0.source.drive.DriveDelegation;
import com.tools0.source.drive.DriveFile;
import com.tools0.source.drive.DriveReadException;
import com.tools0.source.drive.DriveText;
import com.tools0.source.drive.GoogleDriveClient;
import com.tools0.zer0.Zer0Tokens;
import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Google files by link, as the person asking (SMA-191): open a Doc, Sheet, Slides file, PDF or other text file
 * ({@code open_google_file}), list a folder's direct children ({@code drive_list_folder}) and comment on a file
 * ({@code comment_google_doc}). Every call goes to Google as the caller's verified Zer0 email through domain-wide
 * delegation (scope {@code drive}). Unlike the Drive write tools there is no fallback to the connected account: a
 * person only ever reaches what their own Google account can, and these tools never use tools0's index.
 */
@Component
public class GoogleFileTools {

    private static final Logger log = LoggerFactory.getLogger(GoogleFileTools.class);

    public static final String OPEN = "open_google_file";
    public static final String COMMENT = "comment_google_doc";
    public static final String LIST = "drive_list_folder";
    static final Set<String> NAMES = Set.of(OPEN, COMMENT, LIST);

    static final int DEFAULT_CHARS = 40_000;
    static final int MAX_CHARS = 200_000;
    static final int MAX_COMMENT = 2000;
    static final int MAX_QUOTE = 2000;
    static final int MAX_URL = 2000;
    static final int MAX_NAME_FILTER = 200;
    /** Largest file (or Google export) tools0 reads to text. */
    static final long MAX_BYTES = DriveText.MAX_BYTES;

    public static final String NO_EMAIL = "tools0 needs your email to open Google files as you, and none was sent.";
    public static final String NOT_SET_UP = "tools0 can't open Google files as you yet. An admin can set up Google "
            + "Workspace access on tools0's Sources page.";
    public static final String NOT_YOUR_DOMAIN = "tools0 can only open Google files for people on this company's "
            + "verified Google Workspace domain, and your email isn't on one.";

    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,200}");
    private static final Pattern PATH_ID = Pattern.compile("/(?:d|folders)/([A-Za-z0-9_-]+)");
    private static final Pattern QUERY_ID = Pattern.compile("(?:^|&)id=([A-Za-z0-9_-]+)");
    private static final Set<String> HOSTS = Set.of("docs.google.com", "drive.google.com", "sheets.google.com",
            "slides.google.com");

    private final DriveClient drive;
    private final DriveDelegation delegation;

    public GoogleFileTools(DriveClient drive, DriveDelegation delegation) {
        this.drive = drive;
        this.delegation = delegation;
    }

    public List<Map<String, Object>> definitions() {
        Map<String, Object> asker = DocsTools.obj("type", "string", "description",
                "Slack id of the person asking; filled in by the calling application");
        return List.of(
                DocsTools.tool(OPEN, "Open a Google Doc, Sheet, Slides file, PDF or other text file by its link and "
                                + "read its text, as the asking person (only what their own Google account can open). "
                                + "A Sheet comes as each tab (\"Tab: <name>\") then its rows. Opens the link directly, "
                                + "not tools0's index. Read-only.",
                        DocsTools.obj("url", DocsTools.obj("type", "string", "maxLength", MAX_URL, "description",
                                        "Google Docs, Sheets, Slides or Drive file link (or the file id)"),
                                "max_chars", DocsTools.obj("type", "integer", "minimum", 100, "maximum", MAX_CHARS,
                                        "default", DEFAULT_CHARS),
                                "asker_slack_id", asker),
                        List.of("url"), true),
                DocsTools.tool(LIST, "List what is directly inside a Google Drive folder (files and sub-folders, not "
                                + "their contents), as the asking person, with each item's name, link, type, last "
                                + "change and owner. Use it to check what a folder holds, e.g. after copying files "
                                + "into it. Read-only.",
                        DocsTools.obj("folder", DocsTools.obj("type", "string", "maxLength", MAX_URL, "description",
                                        "Drive folder link or folder id (root: the top of the person's My Drive)"),
                                "limit", DocsTools.obj("type", "integer", "minimum", 1, "maximum", DocsTools.MAX_LIMIT,
                                        "default", DocsTools.DEFAULT_LIMIT),
                                "name_contains", DocsTools.obj("type", "string", "maxLength", MAX_NAME_FILTER,
                                        "description", "Only items whose name contains this"),
                                "asker_slack_id", asker),
                        List.of("folder"), true),
                DocsTools.tool(COMMENT, "Add a comment to a Google Doc (or Sheet, Slides or other Drive file) by its "
                                + "link, as the asking person. Optionally quote the text in the file it is about. "
                                + "Adds a comment only; never edits the file.",
                        DocsTools.obj("url", DocsTools.obj("type", "string", "maxLength", MAX_URL, "description",
                                        "Google Docs, Sheets, Slides or Drive file link (or the file id)"),
                                "text", DocsTools.obj("type", "string", "maxLength", MAX_COMMENT),
                                "quote", DocsTools.obj("type", "string", "maxLength", MAX_QUOTE, "description",
                                        "Text in the file the comment is about"),
                                "asker_slack_id", asker),
                        List.of("url", "text"), false));
    }

    DocsTools.Outcome call(long tenantId, String name, JsonObject args, Zer0Tokens.Identity who) {
        if (!NAMES.contains(name)) {
            return DocsTools.Outcome.fail("Unknown tool: " + name);
        }
        DocsTools.onlyDeclared(definitions(), name, args);
        String email = who == null ? null : who.email();
        if (email == null || email.isBlank()) {
            return DocsTools.Outcome.fail(DriveReadException.NO_ACCESS, NO_EMAIL);
        }
        Optional<String> actAs = delegation.actAs(tenantId, email);
        if (actAs.isEmpty()) {
            return DocsTools.Outcome.fail(DriveReadException.NO_ACCESS,
                    delegation.active(tenantId) ? NOT_YOUR_DOMAIN : NOT_SET_UP);
        }
        try {
            return switch (name) {
                case OPEN -> open(tenantId, args, actAs.get());
                case LIST -> list(tenantId, args, actAs.get());
                default -> comment(tenantId, args, actAs.get());
            };
        } catch (DriveReadException e) {
            log.info("Google file tool {} refused for tenant {}: {}", name, tenantId, e.code());
            return DocsTools.Outcome.fail(e.code(), e.getMessage());
        } catch (SourceAccessException e) {
            // Google did not accept tools0's delegated access: the admin has to fix the Workspace setup.
            return DocsTools.Outcome.fail(DriveReadException.NO_ACCESS, e.getMessage());
        } catch (IOException e) {
            String reply = e.getMessage() != null && e.getMessage().startsWith(GoogleDriveClient.NOT_ACCEPTED_PREFIX)
                    ? e.getMessage() : "Google Drive could not be reached. Try again.";
            log.warn("Google file tool {} failed for tenant {}: {} ({})", name, tenantId,
                    e.getClass().getSimpleName(), reply);
            return DocsTools.Outcome.fail(reply);
        }
    }

    private DocsTools.Outcome open(long tenantId, JsonObject args, String actAs) throws IOException {
        String fileId = fileId(DocsTools.requiredText(args, "url", MAX_URL), "url");
        int max = Math.max(100, Math.min(MAX_CHARS, DocsTools.integer(args, "max_chars", DEFAULT_CHARS)));
        DriveFile file = drive.describe(tenantId, fileId, actAs);
        String mime = file.mimeType() == null ? "" : file.mimeType();
        String kind = kind(mime);
        String text = switch (mime) {
            case DriveText.GOOGLE_DOC, DriveText.GOOGLE_SLIDES -> utf8(
                    drive.read(tenantId, fileId, Optional.of("text/plain"), MAX_BYTES, actAs));
            case DriveText.GOOGLE_SHEET -> {
                byte[] xlsx = drive.read(tenantId, fileId, Optional.of(DriveText.XLSX), MAX_BYTES, actAs);
                yield readable(() -> DriveText.sheetTabs(xlsx));
            }
            case DriveText.FOLDER -> throw new DriveReadException(DriveReadException.UNSUPPORTED,
                    "That link is a folder. Use " + LIST + " to see what is in it.");
            default -> stored(tenantId, file, actAs);
        };
        // Drive's text exports start with a byte order mark.
        text = text.startsWith("\uFEFF") ? text.substring(1) : text;
        boolean truncated = text.length() > max;
        log.info("Google file opened over MCP: tenant={} file={} kind={} chars={}", tenantId, fileId, kind,
                text.length());
        return DocsTools.Outcome.ok(DocsTools.obj("title", file.name(), "url", link(file),
                "mime_type", file.mimeType(), "kind", kind,
                "modified_time", file.modifiedTime() == null ? null : file.modifiedTime().toString(),
                "owner_email", file.ownerEmail(), "text", truncated ? text.substring(0, max) : text,
                "truncated", truncated));
    }

    /** A file Drive stores as it is (PDF, Office, text): downloaded and turned into text when tools0 can. */
    private String stored(long tenantId, DriveFile file, String actAs) throws IOException {
        String mime = file.mimeType();
        if (!DriveText.supported(mime) || mime.startsWith("application/vnd.google-apps.")) {
            throw new DriveReadException(DriveReadException.UNSUPPORTED,
                    "tools0 cannot read the text of this kind of file (" + mime + ").");
        }
        if (file.size() != null && file.size() > MAX_BYTES) {
            throw new DriveReadException(DriveReadException.TOO_LARGE, GoogleDriveClient.READ_TOO_LARGE_MESSAGE);
        }
        byte[] bytes = drive.read(tenantId, file.id(), Optional.empty(), MAX_BYTES, actAs);
        return readable(() -> DriveText.XLSX.equals(mime) ? DriveText.sheetTabs(bytes) : DriveText.extract(mime, bytes));
    }

    private interface TextOf {
        String get() throws IOException;
    }

    /** Text from bytes that arrived; bytes that are not readable (a damaged PDF or workbook) are unsupported. */
    private static String readable(TextOf extract) throws DriveReadException {
        try {
            return extract.get();
        } catch (IOException | RuntimeException e) {
            throw new DriveReadException(DriveReadException.UNSUPPORTED, "tools0 could not read the text of that file.");
        }
    }

    private DocsTools.Outcome list(long tenantId, JsonObject args, String actAs) throws IOException {
        String folderId = fileId(DocsTools.requiredText(args, "folder", MAX_URL), "folder");
        int limit = Math.max(1, Math.min(DocsTools.MAX_LIMIT, DocsTools.integer(args, "limit", DocsTools.DEFAULT_LIMIT)));
        String filter = DocsTools.text(args, "name_contains");
        if (filter != null && filter.length() > MAX_NAME_FILTER) {
            throw new DocsTools.BadArgument("name_contains is longer than " + MAX_NAME_FILTER + " characters");
        }
        DriveFile folder = drive.describe(tenantId, folderId, actAs);
        if (!DriveText.FOLDER.equals(folder.mimeType())) {
            throw new DriveReadException(DriveReadException.UNSUPPORTED,
                    "That link is a file, not a folder. Use " + OPEN + " to read it.");
        }
        DriveClient.Children children = drive.listChildren(tenantId, folderId,
                filter == null || filter.isBlank() ? Optional.empty() : Optional.of(filter.strip()), limit, actAs);
        List<Map<String, Object>> items = new ArrayList<>();
        for (DriveFile f : children.files()) {
            items.add(DocsTools.obj("id", f.id(), "name", f.name(), "url", link(f), "mime_type", f.mimeType(),
                    "modified_time", f.modifiedTime() == null ? null : f.modifiedTime().toString(),
                    "owner_email", f.ownerEmail()));
        }
        log.info("Drive folder listed over MCP: tenant={} folder={} items={} total={}", tenantId, folderId,
                items.size(), children.total());
        return DocsTools.Outcome.ok(DocsTools.obj("folder", folder.name(), "url", link(folder), "items", items,
                "total", children.total(), "truncated", children.truncated()));
    }

    private DocsTools.Outcome comment(long tenantId, JsonObject args, String actAs) throws IOException {
        String fileId = fileId(DocsTools.requiredText(args, "url", MAX_URL), "url");
        String text = DocsTools.requiredText(args, "text", MAX_COMMENT);
        String quote = DocsTools.text(args, "quote");
        if (quote != null && quote.length() > MAX_QUOTE) {
            throw new DocsTools.BadArgument("quote is longer than " + MAX_QUOTE + " characters");
        }
        DriveFile file = drive.describe(tenantId, fileId, actAs);
        if (DriveText.FOLDER.equals(file.mimeType())) {
            throw new DriveReadException(DriveReadException.UNSUPPORTED, "A folder cannot have comments.");
        }
        String commentId = drive.addComment(tenantId, fileId, text,
                quote == null || quote.isBlank() ? Optional.empty() : Optional.of(quote.strip()), actAs);
        String base = link(file);
        String url = base + (base.contains("?") ? "&" : "?") + "disco=" + commentId;
        log.info("Google comment added over MCP: tenant={} file={} comment={}", tenantId, fileId, commentId);
        return DocsTools.Outcome.ok(DocsTools.obj("url", url, "comment_id", commentId, "title", file.name()));
    }

    /** doc, sheet, slides, pdf or other. */
    static String kind(String mimeType) {
        return switch (mimeType == null ? "" : mimeType) {
            case DriveText.GOOGLE_DOC -> "doc";
            case DriveText.GOOGLE_SHEET -> "sheet";
            case DriveText.GOOGLE_SLIDES -> "slides";
            case DriveText.PDF -> "pdf";
            default -> "other";
        };
    }

    /**
     * The Drive id in a Google Docs, Sheets, Slides or Drive link ({@code /d/<id>}, {@code /folders/<id>} or
     * {@code ?id=<id>}), or the argument itself when it is a bare id.
     */
    static String fileId(String ref, String field) {
        String v = ref.strip();
        if (ID.matcher(v).matches()) {
            return v;
        }
        URI uri;
        try {
            uri = URI.create(v);
        } catch (IllegalArgumentException e) {
            throw new DocsTools.BadArgument(field + " must be a Google Docs, Sheets, Slides or Drive link");
        }
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        if (!HOSTS.contains(host)) {
            throw new DocsTools.BadArgument(field + " must be a Google Docs, Sheets, Slides or Drive link");
        }
        Matcher path = PATH_ID.matcher(uri.getRawPath() == null ? "" : uri.getRawPath());
        if (path.find()) {
            return path.group(1);
        }
        Matcher query = QUERY_ID.matcher(uri.getRawQuery() == null ? "" : uri.getRawQuery());
        if (query.find()) {
            return query.group(1);
        }
        throw new DocsTools.BadArgument("No file or folder id found in " + field);
    }

    private static String link(DriveFile f) {
        return f.webViewLink() != null ? f.webViewLink() : "https://drive.google.com/open?id=" + f.id();
    }

    private static String utf8(byte[] bytes) {
        return new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
    }
}
