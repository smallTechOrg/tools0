package com.tools0.mcp;

import com.google.gson.JsonObject;
import com.tools0.job.SyncNow;
import com.tools0.source.SourceAccessException;
import com.tools0.source.drive.DriveClient;
import com.tools0.source.drive.DriveConnection;
import com.tools0.source.drive.DriveConnector;
import com.tools0.source.drive.DriveDelegation;
import com.tools0.source.drive.DriveItem;
import com.tools0.source.drive.DriveText;
import com.tools0.source.drive.GoogleDriveClient;
import com.tools0.zer0.Zer0Tokens;
import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Google Drive writes over MCP (C13): create a Doc, Sheet, Slides file or folder, copy (clone) a file, move a file
 * to another folder. A call runs as the person asking when their verified Zer0 email is on the tenant's Workspace domain and domain-wide
 * delegation is set up (SMA-185); otherwise as the Google account the admin connected. Files and folders are named by
 * Drive id only. A write never edits content, renames, deletes or shares anything. After a successful write a Drive
 * sync of the tenant is asked for, exactly as the Sources page's "Sync now" does, so the index follows.
 */
@Component
public class DriveActions {

    private static final Logger log = LoggerFactory.getLogger(DriveActions.class);
    static final int MAX_NAME = 250;
    static final int MAX_TEXT = 200_000;
    static final int MAX_ID = 200;
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]+");

    static final Set<String> NAMES = Set.of("drive_create_file", "drive_copy_file", "drive_move_file");

    private static final Map<String, String> KINDS = Map.of(
            "doc", DriveText.GOOGLE_DOC,
            "sheet", DriveText.GOOGLE_SHEET,
            "slides", DriveText.GOOGLE_SLIDES,
            "folder", DriveText.FOLDER);

    private final DriveConnection connection;
    private final DriveClient drive;
    private final DriveConnector connector;
    private final SyncNow syncNow;
    private final DriveDelegation delegation;

    public DriveActions(DriveConnection connection, DriveClient drive, DriveConnector connector, SyncNow syncNow,
                        DriveDelegation delegation) {
        this.delegation = delegation;
        this.connection = connection;
        this.drive = drive;
        this.connector = connector;
        this.syncNow = syncNow;
    }

    public List<Map<String, Object>> definitions() {
        Map<String, Object> folderId = DocsTools.obj("type", "string", "description",
                "Drive folder id (as in a Drive folder link), or root for the top of My Drive");
        return List.of(
                DocsTools.tool("drive_create_file", "Create a new Google Doc, Sheet, Slides file or folder in the "
                                + "connected Google Drive. A Doc may start with plain or markdown text (headings, lists "
                                + "and links become Doc formatting); Sheets, Slides and folders start empty. Changes "
                                + "Drive: only call it after the person has said what to create.",
                        DocsTools.obj("kind", DocsTools.obj("type", "string", "enum",
                                        List.of("doc", "sheet", "slides", "folder")),
                                "name", DocsTools.obj("type", "string", "maxLength", MAX_NAME),
                                "folder_id", DocsTools.obj("type", "string", "description",
                                        "Drive folder id to create it in; omitted: the top of My Drive"),
                                "text", DocsTools.obj("type", "string", "maxLength", MAX_TEXT,
                                        "description", "Starting text of a Doc (kind doc only)"),
                                "text_format", DocsTools.obj("type", "string", "enum", List.of("plain", "markdown"),
                                        "description", "How text is written; default plain")),
                        List.of("kind", "name"), false),
                DocsTools.tool("drive_copy_file", "Copy, clone or duplicate one Google Drive file by its id. "
                                + "Optionally give the copy a new name (else Drive names it \"Copy of ...\") and a target "
                                + "folder (else the original's folder). Folders cannot be copied. Changes Drive: only call "
                                + "it after the person has said what to copy.",
                        DocsTools.obj("file_id", DocsTools.obj("type", "string", "description",
                                        "Drive id of the file to copy (as in its Drive link)"),
                                "name", DocsTools.obj("type", "string", "maxLength", MAX_NAME,
                                        "description", "Name of the copy"),
                                "folder_id", folderId),
                        List.of("file_id"), false),
                DocsTools.tool("drive_move_file", "Move one Google Drive file or folder, by id, into another folder. "
                                + "It leaves all its current folders; nothing else about it changes. Changes Drive: only "
                                + "call it after the person has said what to move.",
                        DocsTools.obj("file_id", DocsTools.obj("type", "string", "description",
                                        "Drive id of the file or folder to move"),
                                "folder_id", folderId),
                        List.of("file_id", "folder_id"), false));
    }

    DocsTools.Outcome call(long tenantId, String name, JsonObject args, Zer0Tokens.Identity who) {
        try {
            if (!NAMES.contains(name)) {
                return DocsTools.Outcome.fail("Unknown tool: " + name);
            }
            // As the person asking when their email is on the tenant's verified Workspace domain, else the OAuth grant.
            Optional<String> actAs = delegation.actAs(tenantId, who == null ? null : who.email());
            if (actAs.isEmpty() && connection.credential(tenantId).isEmpty()) {
                throw new ToolActions.NotConnected("Google Drive");
            }
            DriveItem item = switch (name) {
                case "drive_create_file" -> create(tenantId, args, actAs);
                case "drive_copy_file" -> copy(tenantId, args, actAs);
                default -> move(tenantId, args, actAs);
            };
            log.info("Drive write over MCP: tenant={} tool={} file={}", tenantId, name, item.id());
            return DocsTools.Outcome.ok(result(item, index(tenantId)));
        } catch (ToolActions.NotConnected e) {
            return DocsTools.Outcome.fail(e.getMessage());
        } catch (SourceAccessException e) {
            // The grant was removed between the check above and the Drive call: same words as that check.
            if (GoogleDriveClient.NOT_CONNECTED_MESSAGE.equals(e.getMessage())) {
                return DocsTools.Outcome.fail(new ToolActions.NotConnected("Google Drive").getMessage());
            }
            return DocsTools.Outcome.fail(e.getMessage());
        } catch (IOException e) {
            String reply = plain(e.getMessage());
            // reply is one of our own fixed messages (never Google's raw body), so it is safe to log.
            log.warn("Drive write {} failed for tenant {}: {} ({}) file={}", name, tenantId, e.getClass().getSimpleName(),
                    reply, DocsTools.text(args, "file_id"));
            return DocsTools.Outcome.fail(reply);
        }
    }

    private DriveItem create(long tenantId, JsonObject args, Optional<String> actAs) throws IOException {
        String kind = DocsTools.text(args, "kind");
        if (kind == null || kind.isBlank()) {
            throw new DocsTools.BadArgument("kind is required");
        }
        String mimeType = KINDS.get(kind.strip().toLowerCase(Locale.ROOT));
        if (mimeType == null) {
            throw new DocsTools.BadArgument("kind must be doc, sheet, slides or folder");
        }
        String fileName = name(args, true);
        Optional<String> folder = id(args, "folder_id", false);
        String text = DocsTools.text(args, "text");
        String format = DocsTools.text(args, "text_format");
        String mediaType = DriveClient.PLAIN_TEXT;
        if (format != null && !format.isBlank()) {
            mediaType = switch (format.strip().toLowerCase(Locale.ROOT)) {
                case "plain" -> DriveClient.PLAIN_TEXT;
                case "markdown" -> DriveClient.MARKDOWN;
                default -> throw new DocsTools.BadArgument("text_format must be plain or markdown");
            };
        }
        Optional<DriveClient.DocText> docText = Optional.empty();
        if (text != null && !text.isEmpty()) {
            if (!DriveText.GOOGLE_DOC.equals(mimeType)) {
                throw new DocsTools.BadArgument("text is only for kind doc");
            }
            if (text.length() > MAX_TEXT) {
                throw new DocsTools.BadArgument("text is longer than " + MAX_TEXT + " characters");
            }
            docText = Optional.of(new DriveClient.DocText(mediaType, text));
        }
        return drive.createFile(tenantId, fileName, mimeType, folder, docText, actAs);
    }

    private DriveItem copy(long tenantId, JsonObject args, Optional<String> actAs) throws IOException {
        String fileId = id(args, "file_id", true).orElseThrow();
        String newName = name(args, false);
        Optional<String> folder = id(args, "folder_id", false);
        return drive.copyFile(tenantId, fileId, Optional.ofNullable(newName), folder, actAs);
    }

    private DriveItem move(long tenantId, JsonObject args, Optional<String> actAs) throws IOException {
        String fileId = id(args, "file_id", true).orElseThrow();
        String folder = id(args, "folder_id", true).orElseThrow();
        return drive.moveFile(tenantId, fileId, folder, actAs);
    }

    /** What happened to the index: a Drive sync is asked for only when folders are chosen. Never fails the write. */
    private String index(long tenantId) {
        try {
            if (connection.credential(tenantId).isEmpty() || connection.folders(tenantId).isEmpty()) {
                return "not_indexed";
            }
            SyncNow.Result result = syncNow.request(tenantId, connector);
            return switch (result.outcome()) {
                case STARTED -> "sync_started";
                case REQUESTED -> "sync_requested";
                case ALREADY_RUNNING -> "sync_already_running";
                case FAILED -> "sync_failed";
            };
        } catch (RuntimeException e) {
            log.warn("Drive sync after a write could not start for tenant {}: {}", tenantId, e.getClass().getSimpleName());
            return "sync_failed";
        }
    }

    private static Map<String, Object> result(DriveItem item, String index) {
        return DocsTools.obj("file_id", item.id(), "name", item.name(), "mime_type", item.mimeType(),
                "web_view_link", item.webViewLink(),
                "parent_ids", item.parentIds() == null ? List.of() : item.parentIds(), "index", index);
    }

    /** Drive's own refusals are passed on as they are; anything else (a network failure) gets a plain sentence. */
    private static String plain(String message) {
        if (message != null && (message.equals(GoogleDriveClient.NOT_FOUND_MESSAGE)
                || message.equals(GoogleDriveClient.NO_PERMISSION_MESSAGE)
                || message.startsWith(GoogleDriveClient.NOT_ACCEPTED_PREFIX))) {
            return message;
        }
        return "Google Drive could not be reached. Try again.";
    }

    private static String name(JsonObject args, boolean required) {
        String v = DocsTools.text(args, "name");
        if (v == null || v.isBlank()) {
            if (required) {
                throw new DocsTools.BadArgument("name is required");
            }
            return null;
        }
        if (v.length() > MAX_NAME) {
            throw new DocsTools.BadArgument("name is longer than " + MAX_NAME + " characters");
        }
        return v.strip();
    }

    /** A Drive id: letters, digits, '-' and '_' only ("root" is one too). */
    private static Optional<String> id(JsonObject args, String field, boolean required) {
        String v = DocsTools.text(args, field);
        if (v == null || v.isBlank()) {
            if (required) {
                throw new DocsTools.BadArgument(field + " is required");
            }
            return Optional.empty();
        }
        String id = v.strip();
        if (id.length() > MAX_ID || !ID.matcher(id).matches()) {
            throw new DocsTools.BadArgument(field + " must be a Drive id (letters, digits, - and _ only)");
        }
        return Optional.of(id);
    }
}
