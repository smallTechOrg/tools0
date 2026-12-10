package com.tools0.mcp;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.tools0.source.SourceAccessException;
import com.tools0.source.drive.DriveClient;
import com.tools0.source.drive.DriveConnection;
import com.tools0.source.drive.DriveDelegation;
import com.tools0.source.drive.DriveItem;
import com.tools0.source.drive.DriveText;
import com.tools0.source.gmail.GmailClient;
import com.tools0.source.gmail.GmailClient.AttachmentInfo;
import com.tools0.source.gmail.GmailClient.MessageAttachments;
import com.tools0.source.gmail.GmailConnection;
import com.tools0.zer0.Zer0Tokens;
import java.io.IOException;
import java.util.ArrayList;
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
 * Gmail attachments to Drive over MCP (SMA-186). {@code gmail_list_attachments} finds the ids; 
 * {@code gmail_save_attachment_to_drive} downloads one attachment as the caller (domain-wide delegation, scope
 * gmail.readonly, subject = the caller's verified Zer0 email) and uploads it to a Drive folder as the caller (C14), or
 * as the connected Google account when delegation does not apply to them. A caller only ever reaches their own
 * mailbox: the mailbox is never an argument.
 */
@Component
public class GmailActions {

    private static final Logger log = LoggerFactory.getLogger(GmailActions.class);

    public static final String LIST = "gmail_list_attachments";
    public static final String SAVE = "gmail_save_attachment_to_drive";
    static final Set<String> NAMES = Set.of(LIST, SAVE);

    /** Largest attachment tools0 will copy to Drive. */
    public static final long MAX_BYTES = 25L * 1024 * 1024;
    static final int MAX_MESSAGES = 10;
    static final int MAX_QUERY = 500;

    public static final String NO_ACCESS = "tools0 can't read your Gmail yet. An admin can set up Google Workspace "
            + "access on tools0's Sources page.";
    public static final String NOT_YOUR_DOMAIN = "tools0 can only read the Gmail of people on this company's verified "
            + "Google Workspace domain, and your email isn't on one.";
    public static final String NO_EMAIL = "tools0 needs your email to read your Gmail, and none was sent.";
    public static final String NO_MESSAGE = "Gmail has no message with that id in your mailbox.";

    private static final Pattern MESSAGE_ID = Pattern.compile("[A-Za-z0-9_-]{1,100}");
    private static final Pattern ATTACHMENT_ID = Pattern.compile("[A-Za-z0-9_.=-]{1,2000}");

    /** Extension -> (media type to upload, Google format Drive converts it to). */
    private record Convertible(String mediaType, String google) {}

    private static final Map<String, Convertible> CONVERTIBLE = Map.ofEntries(
            Map.entry("docx", new Convertible("application/vnd.openxmlformats-officedocument.wordprocessingml.document", DriveText.GOOGLE_DOC)),
            Map.entry("doc", new Convertible("application/msword", DriveText.GOOGLE_DOC)),
            Map.entry("odt", new Convertible("application/vnd.oasis.opendocument.text", DriveText.GOOGLE_DOC)),
            Map.entry("rtf", new Convertible("application/rtf", DriveText.GOOGLE_DOC)),
            Map.entry("txt", new Convertible("text/plain", DriveText.GOOGLE_DOC)),
            Map.entry("xlsx", new Convertible("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", DriveText.GOOGLE_SHEET)),
            Map.entry("xls", new Convertible("application/vnd.ms-excel", DriveText.GOOGLE_SHEET)),
            Map.entry("ods", new Convertible("application/vnd.oasis.opendocument.spreadsheet", DriveText.GOOGLE_SHEET)),
            Map.entry("csv", new Convertible("text/csv", DriveText.GOOGLE_SHEET)),
            Map.entry("pptx", new Convertible("application/vnd.openxmlformats-officedocument.presentationml.presentation", DriveText.GOOGLE_SLIDES)),
            Map.entry("ppt", new Convertible("application/vnd.ms-powerpoint", DriveText.GOOGLE_SLIDES)),
            Map.entry("odp", new Convertible("application/vnd.oasis.opendocument.presentation", DriveText.GOOGLE_SLIDES)));

    private final GmailConnection gmail;
    private final GmailClient client;
    private final DriveClient drive;
    private final DriveConnection driveConnection;
    private final DriveDelegation delegation;
    private final DriveActions driveActions;

    public GmailActions(GmailConnection gmail, GmailClient client, DriveClient drive, DriveConnection driveConnection,
                        DriveDelegation delegation, DriveActions driveActions) {
        this.gmail = gmail;
        this.client = client;
        this.drive = drive;
        this.driveConnection = driveConnection;
        this.delegation = delegation;
        this.driveActions = driveActions;
    }

    public List<Map<String, Object>> definitions() {
        return List.of(
                DocsTools.tool(LIST, "List the files attached to the asking person's own Gmail messages, with each "
                                + "attachment's id, name, type and size, so one can be saved to Drive. Give a message_id, "
                                + "or a Gmail search query (like from:ana has:attachment newer_than:7d); only the person's "
                                + "own mailbox is ever read. Read-only.",
                        DocsTools.obj("message_id", DocsTools.obj("type", "string", "description",
                                        "Gmail message id, from an earlier result"),
                                "query", DocsTools.obj("type", "string", "maxLength", MAX_QUERY, "description",
                                        "Gmail search; only messages with attachments are listed (up to "
                                                + MAX_MESSAGES + ")")),
                        List.of(), true),
                DocsTools.tool(SAVE, "Save one attachment of the asking person's own Gmail message into a Google Drive "
                                + "folder, as that person. Find message_id and attachment_id (or the file name) with "
                                + "gmail_list_attachments. Optionally rename it and convert Office files to Google Docs, "
                                + "Sheets or Slides (convert: true). Files over 25 MB are refused. Changes Drive: only call "
                                + "it after the person has said what to save and where.",
                        DocsTools.obj("message_id", DocsTools.obj("type", "string", "description", "Gmail message id"),
                                "attachment_id", DocsTools.obj("type", "string", "description",
                                        "Attachment id from gmail_list_attachments"),
                                "filename", DocsTools.obj("type", "string", "description",
                                        "Attachment file name, if there is no attachment_id"),
                                "folder_id", DocsTools.obj("type", "string", "description",
                                        "Drive folder id to save into, or root for the top of My Drive"),
                                "name", DocsTools.obj("type", "string", "maxLength", DriveActions.MAX_NAME,
                                        "description", "Name of the saved file; default the attachment's name"),
                                "convert", DocsTools.obj("type", "boolean", "description",
                                        "Convert a Word, Excel or PowerPoint (or text/CSV) file to a Google Doc, Sheet or "
                                                + "Slides; default false keeps the original format")),
                        List.of("message_id", "folder_id"), false));
    }

    DocsTools.Outcome call(long tenantId, String name, JsonObject args, Zer0Tokens.Identity who) {
        try {
            if (!NAMES.contains(name)) {
                return DocsTools.Outcome.fail("Unknown tool: " + name);
            }
            String email = who == null ? null : who.email();
            if (email == null || email.isBlank()) {
                return DocsTools.Outcome.fail(NO_EMAIL);
            }
            if (!gmail.hasAccess(tenantId)) {
                return DocsTools.Outcome.fail(NO_ACCESS);
            }
            if (!gmail.mayActAs(tenantId, email)) {
                return DocsTools.Outcome.fail(NOT_YOUR_DOMAIN);
            }
            String mailbox = email.strip().toLowerCase(Locale.ROOT);
            return LIST.equals(name) ? list(tenantId, mailbox, args) : save(tenantId, mailbox, args);
        } catch (ToolActions.NotConnected e) {
            return DocsTools.Outcome.fail(e.getMessage());
        } catch (GmailClient.TooLargeException e) {
            return DocsTools.Outcome.fail(tooLarge(null, -1));
        } catch (SourceAccessException e) {
            if (com.tools0.source.drive.GoogleDriveClient.NOT_CONNECTED_MESSAGE.equals(e.getMessage())) {
                return DocsTools.Outcome.fail(new ToolActions.NotConnected("Google Drive").getMessage());
            }
            return DocsTools.Outcome.fail(e.getMessage());
        } catch (IOException e) {
            log.warn("Gmail tool {} failed for tenant {}: {}", name, tenantId, e.getClass().getSimpleName());
            String message = e.getMessage();
            return DocsTools.Outcome.fail(DriveActions.plain(message).equals(message) ? message
                    : "Gmail or Google Drive could not be reached. Try again.");
        }
    }

    private DocsTools.Outcome list(long tenantId, String mailbox, JsonObject args) throws IOException {
        String messageId = DocsTools.text(args, "message_id");
        String query = DocsTools.text(args, "query");
        boolean hasId = messageId != null && !messageId.isBlank();
        boolean hasQuery = query != null && !query.isBlank();
        if (!hasId && !hasQuery) {
            throw new DocsTools.BadArgument("message_id or query is required");
        }
        if (hasQuery && query.length() > MAX_QUERY) {
            throw new DocsTools.BadArgument("query is longer than " + MAX_QUERY + " characters");
        }
        String key = gmail.keyJson(tenantId);
        List<String> ids = new ArrayList<>();
        if (hasId) {
            ids.add(messageId(messageId));
        } else {
            ids.addAll(client.messageIds(key, mailbox, "has:attachment " + query.strip(), MAX_MESSAGES));
        }
        List<Map<String, Object>> messages = new ArrayList<>();
        for (String id : ids.stream().limit(MAX_MESSAGES).toList()) {
            MessageAttachments found = client.attachments(key, mailbox, id);
            if (found == null) {
                if (hasId) {
                    return DocsTools.Outcome.fail(NO_MESSAGE);
                }
                continue;
            }
            if (found.attachments().isEmpty() && !hasId) {
                continue;
            }
            List<Map<String, Object>> files = new ArrayList<>();
            for (AttachmentInfo a : found.attachments()) {
                files.add(DocsTools.obj("attachment_id", a.attachmentId(), "filename", a.filename(),
                        "mime_type", a.mimeType() == null ? "" : a.mimeType(), "size_bytes", a.size()));
            }
            messages.add(DocsTools.obj("message_id", found.messageId() == null ? id : found.messageId(),
                    "subject", found.subject() == null ? "" : found.subject(),
                    "from", found.from() == null ? "" : found.from(),
                    "date", found.date() == null ? "" : found.date(), "attachments", files));
        }
        log.info("Gmail attachments listed over MCP: tenant={} messages={}", tenantId, messages.size());
        return DocsTools.Outcome.ok(DocsTools.obj("messages", messages));
    }

    private DocsTools.Outcome save(long tenantId, String mailbox, JsonObject args) throws IOException {
        String messageId = messageId(DocsTools.text(args, "message_id"));
        String attachmentId = DocsTools.text(args, "attachment_id");
        String filename = DocsTools.text(args, "filename");
        boolean hasId = attachmentId != null && !attachmentId.isBlank();
        boolean hasName = filename != null && !filename.isBlank();
        if (!hasId && !hasName) {
            throw new DocsTools.BadArgument("attachment_id or filename is required");
        }
        if (hasId && !ATTACHMENT_ID.matcher(attachmentId.strip()).matches()) {
            throw new DocsTools.BadArgument("attachment_id is not a Gmail attachment id");
        }
        String folder = DriveActions.id(args, "folder_id", true).orElseThrow();
        String newName = DriveActions.name(args, false);
        boolean convert = flag(args, "convert");

        Optional<String> actAs = delegation.actAs(tenantId, mailbox);
        if (actAs.isEmpty() && driveConnection.credential(tenantId).isEmpty()) {
            throw new ToolActions.NotConnected("Google Drive");
        }
        String key = gmail.keyJson(tenantId);
        MessageAttachments message = client.attachments(key, mailbox, messageId);
        if (message == null) {
            return DocsTools.Outcome.fail(NO_MESSAGE);
        }
        AttachmentInfo chosen = choose(message, hasId ? attachmentId.strip() : null, hasName ? filename.strip() : null);
        if (chosen == null) {
            return DocsTools.Outcome.fail(message.attachments().isEmpty()
                    ? "That message has no attachments."
                    : "No attachment on that message matches. It has: " + names(message) + ".");
        }
        if (chosen.size() > MAX_BYTES) {
            return DocsTools.Outcome.fail(tooLarge(chosen.filename(), chosen.size()));
        }
        String extension = extension(chosen.filename());
        Convertible target = null;
        if (convert) {
            target = CONVERTIBLE.get(extension);
            if (target == null) {
                return DocsTools.Outcome.fail(chosen.filename() + " can't be converted to a Google Doc, Sheet or "
                        + "Slides. Save it without convert to keep its format.");
            }
        }
        byte[] bytes;
        try {
            bytes = client.attachment(key, mailbox, messageId, chosen.attachmentId(), MAX_BYTES);
        } catch (GmailClient.TooLargeException e) {
            return DocsTools.Outcome.fail(tooLarge(chosen.filename(), Math.max(chosen.size(), MAX_BYTES + 1)));
        }
        String fileName = newName != null ? newName : chosen.filename();
        if (target != null && newName == null && !extension.isEmpty()) {
            fileName = fileName.substring(0, fileName.length() - extension.length() - 1);
        }
        String mediaType = target != null ? target.mediaType()
                : chosen.mimeType() == null || chosen.mimeType().isBlank() ? "application/octet-stream"
                : chosen.mimeType();
        DriveItem item = drive.uploadFile(tenantId, fileName, mediaType, bytes,
                Optional.ofNullable(target).map(Convertible::google), Optional.of(folder), actAs);
        log.info("Gmail attachment saved to Drive over MCP: tenant={} file={} bytes={}", tenantId, item.id(), bytes.length);
        return DocsTools.Outcome.ok(DriveActions.result(item, driveActions.index(tenantId)));
    }

    private static AttachmentInfo choose(MessageAttachments message, String attachmentId, String filename) {
        if (attachmentId != null) {
            for (AttachmentInfo a : message.attachments()) {
                if (a.attachmentId().equals(attachmentId)) {
                    return a;
                }
            }
        }
        if (filename != null) {
            List<AttachmentInfo> same = message.attachments().stream()
                    .filter(a -> a.filename().equalsIgnoreCase(filename)).toList();
            if (same.size() == 1) {
                return same.get(0);
            }
            if (same.size() > 1) {
                throw new DocsTools.BadArgument("More than one attachment is called " + filename
                        + ". Use attachment_id from gmail_list_attachments.");
            }
        }
        return null;
    }

    private static String names(MessageAttachments message) {
        return String.join(", ", message.attachments().stream().map(AttachmentInfo::filename).toList());
    }

    static String tooLarge(String filename, long size) {
        String what = filename == null ? "That attachment" : filename;
        String sized = size < 0 ? "" : String.format(Locale.ROOT, " is %.1f MB; tools0", size / (1024.0 * 1024.0));
        return what + (sized.isEmpty() ? " is larger than 25 MB; tools0" : sized)
                + " saves attachments up to 25 MB. Download it from Gmail and upload it to Drive yourself.";
    }

    private static String extension(String filename) {
        int dot = filename.lastIndexOf('.');
        return dot < 0 || dot == filename.length() - 1 ? "" : filename.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private static String messageId(String v) {
        if (v == null || v.isBlank()) {
            throw new DocsTools.BadArgument("message_id is required");
        }
        if (!MESSAGE_ID.matcher(v.strip()).matches()) {
            throw new DocsTools.BadArgument("message_id is not a Gmail message id");
        }
        return v.strip();
    }

    private static boolean flag(JsonObject args, String field) {
        JsonElement e = args.get(field);
        if (e == null || e.isJsonNull()) {
            return false;
        }
        if (e.isJsonPrimitive() && e.getAsJsonPrimitive().isBoolean()) {
            return e.getAsBoolean();
        }
        String s = e.isJsonPrimitive() ? e.getAsString().strip().toLowerCase(Locale.ROOT) : "";
        if (s.equals("true") || s.equals("false")) {
            return s.equals("true");
        }
        throw new DocsTools.BadArgument(field + " must be true or false");
    }
}
