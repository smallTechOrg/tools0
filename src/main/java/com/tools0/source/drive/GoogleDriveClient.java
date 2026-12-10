package com.tools0.source.drive;

import com.tools0.config.Tools0Properties;
import com.tools0.crypto.TokenCipher;
import com.tools0.source.Folder;
import com.tools0.source.SourceAccessException;
import com.tools0.source.SourceCredential;
import com.tools0.source.gmail.HttpGmailClient;
import com.google.api.client.http.ByteArrayContent;
import com.google.api.client.http.HttpRequestInitializer;
import com.google.api.client.http.HttpResponseException;
import com.google.api.client.http.javanet.NetHttpTransport;
import com.google.api.client.json.gson.GsonFactory;
import com.google.api.services.drive.Drive;
import com.google.api.services.drive.model.Comment;
import com.google.api.services.drive.model.DriveList;
import com.google.api.services.drive.model.File;
import com.google.api.services.drive.model.FileList;
import com.google.api.services.drive.model.User;
import com.google.auth.http.HttpCredentialsAdapter;
import com.google.auth.oauth2.UserCredentials;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Google Drive over the v3 API, signed in as the admin who connected Drive (their stored
 * refresh token; scope {@code drive}, or {@code drive.readonly} for tenants connected before
 * SMA-180, whose write calls then fail with {@link #WRITE_SCOPE_MESSAGE}). The API client is built on first use and rebuilt when
 * the stored grant changes, so connecting, reconnecting and disconnecting take effect
 * without a restart and nothing here can fail application startup.
 */
@Component
public class GoogleDriveClient implements DriveClient {

    public static final String RECONNECT_MESSAGE =
            "Google access was revoked or expired. Reconnect Google Drive on the Sources page.";
    public static final String NOT_CONNECTED_MESSAGE =
            "Google Drive is not connected. Connect it on the Sources page.";
    /** A write with a read-only grant (connected before SMA-180). */
    public static final String WRITE_SCOPE_MESSAGE = "Google Drive is connected read-only. An admin must reconnect "
            + "Google on the Sources page to enable Drive writes.";
    public static final String NOT_FOUND_MESSAGE =
            "Google Drive has no file or folder with that id, or the connected account cannot see it.";
    public static final String NO_PERMISSION_MESSAGE =
            "The connected Google account is not allowed to change that file or folder.";
    /** The same refusals when the call was made as the person asking (domain-wide delegation, SMA-185). */
    public static final String NOT_FOUND_AS_USER_MESSAGE =
            "Google Drive has no file or folder with that id, or you cannot see it.";
    public static final String NO_PERMISSION_AS_USER_MESSAGE = "You are not allowed to change that file or folder.";
    public static final String DELEGATION_DENIED_MESSAGE = "Google did not accept tools0's delegated Drive access. "
            + "Check that " + HttpGmailClient.DRIVE_SCOPE + " is added to tools0's service account client under "
            + "Domain-wide delegation in the Google Admin console.";
    /** Reads as the person asking (open, list, comment). */
    public static final String READ_NOT_FOUND_MESSAGE =
            "Google Drive has no file or folder at that link, or you cannot see it.";
    public static final String READ_TOO_LARGE_MESSAGE = "That file is too large for tools0 to open.";
    public static final String READ_UNSUPPORTED_MESSAGE = "Google Drive cannot give tools0 the text of that file.";
    public static final String COMMENT_NO_ACCESS_MESSAGE = "You are not allowed to comment on that file.";
    public static final String READ_NO_ACCESS_MESSAGE = "You are not allowed to open that file.";
    /** Followed by Google's reason code. */
    public static final String NOT_ACCEPTED_PREFIX = "Google Drive did not accept the request: ";

    private static final String FILE_FIELDS = "nextPageToken, files(id, name, mimeType, modifiedTime, webViewLink, "
            + "size, owners(displayName, emailAddress))";
    private static final String FOLDER_FIELDS = "nextPageToken, files(id, name)";
    /** What a write returns. */
    private static final String ITEM_FIELDS = "id, name, mimeType, webViewLink, parents";
    private static final Set<String> CREATABLE = Set.of(DriveText.GOOGLE_DOC, DriveText.GOOGLE_SHEET,
            DriveText.GOOGLE_SLIDES, DriveText.FOLDER);
    private static final Set<String> CONVERTIBLE = Set.of(DriveText.GOOGLE_DOC, DriveText.GOOGLE_SHEET,
            DriveText.GOOGLE_SLIDES);
    private static final String IS_FOLDER = "mimeType = '" + DriveText.FOLDER + "'";
    private static final int PAGE_SIZE = 1000;
    private static final int CONNECT_TIMEOUT_MS = 20_000;
    private static final int READ_TIMEOUT_MS = 120_000;

    /** The API client built for one stored grant. */
    private record Session(String encryptedRefreshToken, Drive drive) {}

    /** Told about each file found while walking folders; returns false to stop the walk. */
    private interface FileVisitor {
        boolean visit(File file);
    }

    private final Tools0Properties.Google google;
    private final DriveConnection connection;
    private final TokenCipher cipher;
    private final DriveDelegation delegation;
    private final Map<Long, Session> sessions = new ConcurrentHashMap<>();
    /** Null in production: Google's own addresses. Tests point these at a local stand-in. */
    private final String driveRootUrl;
    private final URI tokenServerUri;

    @Autowired
    public GoogleDriveClient(Tools0Properties props, DriveConnection connection, TokenCipher cipher,
                             DriveDelegation delegation) {
        this(props, connection, cipher, delegation, null, null);
    }

    GoogleDriveClient(Tools0Properties props, DriveConnection connection, TokenCipher cipher,
                      DriveDelegation delegation, String driveRootUrl, URI tokenServerUri) {
        this.google = props.google();
        this.connection = connection;
        this.cipher = cipher;
        this.delegation = delegation;
        this.driveRootUrl = driveRootUrl;
        this.tokenServerUri = tokenServerUri;
    }

    @Override
    public List<DriveFile> listFiles(long tenantId, List<String> folderIds) throws IOException {
        if (folderIds.isEmpty()) {
            return List.of();
        }
        try {
            Map<String, DriveFile> files = new LinkedHashMap<>();
            walk(drive(tenantId), folderIds, FILE_FIELDS, f -> {
                files.putIfAbsent(f.getId(), toDriveFile(f));
                return true;
            });
            return new ArrayList<>(files.values());
        } catch (IOException e) {
            throw translate(e);
        }
    }

    @Override
    public int countIndexableFiles(long tenantId, String folderId, int cap) throws IOException {
        try {
            Set<String> counted = new HashSet<>();
            walk(drive(tenantId), List.of(folderId), "nextPageToken, files(id, mimeType, size)", f -> {
                if (DriveText.indexable(f.getMimeType(), f.getSize())) {
                    counted.add(f.getId());
                }
                return counted.size() < cap;
            });
            return Math.min(counted.size(), cap);
        } catch (IOException e) {
            throw translate(e);
        }
    }

    /**
     * Breadth-first walk of the folders (or shared drives) and everything below them.
     * Sub-folders are followed, not reported.
     */
    private static void walk(Drive drive, List<String> folderIds, String fields, FileVisitor visitor)
            throws IOException {
        Set<String> visited = new HashSet<>(folderIds);
        Deque<String> queue = new ArrayDeque<>(folderIds);
        while (!queue.isEmpty()) {
            String folderId = queue.poll();
            String pageToken = null;
            do {
                FileList page = drive.files().list()
                        .setQ(inParent(folderId) + " and trashed = false")
                        .setSupportsAllDrives(true)
                        .setIncludeItemsFromAllDrives(true)
                        .setPageSize(PAGE_SIZE)
                        .setFields(fields)
                        .setPageToken(pageToken)
                        .execute();
                for (File f : page.getFiles()) {
                    if (DriveText.FOLDER.equals(f.getMimeType())) {
                        if (visited.add(f.getId())) {
                            queue.add(f.getId());
                        }
                    } else if (!visitor.visit(f)) {
                        return;
                    }
                }
                pageToken = page.getNextPageToken();
            } while (pageToken != null);
        }
    }

    @Override
    public byte[] fetchContent(long tenantId, DriveFile file) throws IOException {
        try {
            Drive drive = drive(tenantId);
            Optional<String> exportAs = DriveText.exportMimeType(file.mimeType());
            try (InputStream in = exportAs.isPresent()
                    ? drive.files().export(file.id(), exportAs.get()).executeMediaAsInputStream()
                    : drive.files().get(file.id()).setSupportsAllDrives(true).executeMediaAsInputStream()) {
                return in.readAllBytes();
            }
        } catch (IOException e) {
            throw translate(e);
        }
    }

    @Override
    public List<Folder> childFolders(long tenantId, String parentId) throws IOException {
        return listFolders(tenantId, inParent(parentId) + " and " + IS_FOLDER + " and trashed = false");
    }

    @Override
    public List<Folder> sharedWithMe(long tenantId) throws IOException {
        return listFolders(tenantId, "sharedWithMe = true and " + IS_FOLDER + " and trashed = false");
    }

    private List<Folder> listFolders(long tenantId, String query) throws IOException {
        try {
            Drive drive = drive(tenantId);
            List<Folder> folders = new ArrayList<>();
            String pageToken = null;
            do {
                FileList page = drive.files().list()
                        .setQ(query)
                        .setSupportsAllDrives(true)
                        .setIncludeItemsFromAllDrives(true)
                        .setOrderBy("name")
                        .setPageSize(PAGE_SIZE)
                        .setFields(FOLDER_FIELDS)
                        .setPageToken(pageToken)
                        .execute();
                for (File f : page.getFiles()) {
                    folders.add(new Folder(f.getId(), f.getName()));
                }
                pageToken = page.getNextPageToken();
            } while (pageToken != null);
            return folders;
        } catch (IOException e) {
            throw translate(e);
        }
    }

    @Override
    public List<Folder> sharedDrives(long tenantId) throws IOException {
        try {
            Drive drive = drive(tenantId);
            List<Folder> drives = new ArrayList<>();
            String pageToken = null;
            do {
                DriveList page = drive.drives().list()
                        .setPageSize(100)
                        .setFields("nextPageToken, drives(id, name)")
                        .setPageToken(pageToken)
                        .execute();
                for (com.google.api.services.drive.model.Drive d : page.getDrives()) {
                    drives.add(new Folder(d.getId(), d.getName()));
                }
                pageToken = page.getNextPageToken();
            } while (pageToken != null);
            return drives;
        } catch (IOException e) {
            throw translate(e);
        }
    }

    @Override
    public DriveItem createFile(long tenantId, String name, String mimeType, Optional<String> parentId,
                                Optional<DocText> docText, Optional<String> actAs) throws IOException {
        if (!CREATABLE.contains(mimeType)) {
            throw new IllegalArgumentException("Cannot create a file of type " + mimeType);
        }
        if (docText.isPresent()) {
            if (!DriveText.GOOGLE_DOC.equals(mimeType)) {
                throw new IllegalArgumentException("Only a Google Doc can start with text");
            }
            String mediaType = docText.get().mediaType();
            if (!PLAIN_TEXT.equals(mediaType) && !MARKDOWN.equals(mediaType)) {
                throw new IllegalArgumentException("Doc text must be " + PLAIN_TEXT + " or " + MARKDOWN);
            }
        }
        File metadata = new File().setName(name).setMimeType(mimeType);
        parentId.ifPresent(id -> metadata.setParents(List.of(id)));
        try {
            Drive drive = writer(tenantId, actAs);
            Drive.Files.Create create;
            if (docText.isPresent()) {
                byte[] text = docText.get().text().getBytes(StandardCharsets.UTF_8);
                create = drive.files().create(metadata, new ByteArrayContent(docText.get().mediaType(), text));
                // One multipart request (metadata and text), not a resumable upload session.
                create.getMediaHttpUploader().setDirectUploadEnabled(true);
            } else {
                create = drive.files().create(metadata);
            }
            return toDriveItem(create.setSupportsAllDrives(true).setFields(ITEM_FIELDS).execute());
        } catch (IOException e) {
            throw translateWrite(e, actAs.isPresent());
        }
    }

    @Override
    public DriveItem uploadFile(long tenantId, String name, String mediaType, byte[] content,
                                Optional<String> convertTo, Optional<String> parentId, Optional<String> actAs)
            throws IOException {
        if (convertTo.isPresent() && !CONVERTIBLE.contains(convertTo.get())) {
            throw new IllegalArgumentException("Cannot convert an upload to " + convertTo.get());
        }
        File metadata = new File().setName(name);
        convertTo.ifPresent(metadata::setMimeType);
        parentId.ifPresent(id -> metadata.setParents(List.of(id)));
        try {
            Drive.Files.Create create = writer(tenantId, actAs).files()
                    .create(metadata, new ByteArrayContent(mediaType, content));
            // Resumable upload (metadata -> session URI -> bytes), which Drive documents for files over 5 MB; the
            // 25 MB cap of C15 would be too much for one multipart request. The library sends the bytes in chunks.
            return toDriveItem(create.setSupportsAllDrives(true).setFields(ITEM_FIELDS).execute());
        } catch (IOException e) {
            throw translateWrite(e, actAs.isPresent());
        }
    }

    @Override
    public DriveItem copyFile(long tenantId, String fileId, Optional<String> newName, Optional<String> parentId,
                              Optional<String> actAs) throws IOException {
        File metadata = new File();
        newName.ifPresent(metadata::setName);
        parentId.ifPresent(id -> metadata.setParents(List.of(id)));
        try {
            return toDriveItem(writer(tenantId, actAs).files().copy(fileId, metadata)
                    .setSupportsAllDrives(true)
                    .setFields(ITEM_FIELDS)
                    .execute());
        } catch (IOException e) {
            throw translateWrite(e, actAs.isPresent());
        }
    }

    @Override
    public DriveItem moveFile(long tenantId, String fileId, String newParentId, Optional<String> actAs)
            throws IOException {
        try {
            Drive drive = writer(tenantId, actAs);
            File current = drive.files().get(fileId).setSupportsAllDrives(true).setFields(ITEM_FIELDS).execute();
            // "root" is an alias; the parents Drive reports carry My Drive's real id.
            String target = MY_DRIVE.equals(newParentId)
                    ? drive.files().get(MY_DRIVE).setSupportsAllDrives(true).setFields("id").execute().getId()
                    : newParentId;
            List<String> parents = current.getParents() == null ? List.of() : current.getParents();
            List<String> leave = parents.stream().filter(p -> !p.equals(target)).toList();
            if (leave.isEmpty() && parents.contains(target)) {
                return toDriveItem(current);
            }
            Drive.Files.Update update = drive.files().update(fileId, new File())
                    .setAddParents(target)
                    .setSupportsAllDrives(true)
                    .setFields(ITEM_FIELDS);
            if (!leave.isEmpty()) {
                update.setRemoveParents(String.join(",", leave));
            }
            return toDriveItem(update.execute());
        } catch (IOException e) {
            throw translateWrite(e, actAs.isPresent());
        }
    }

    /** What a read as the person asking needs to know about a file. */
    private static final String DESCRIBE_FIELDS = "id, name, mimeType, modifiedTime, webViewLink, size, "
            + "owners(displayName, emailAddress)";
    /** Pages of children read at most to count them (so {@code total} is exact up to this many pages). */
    static final int MAX_CHILD_PAGES = 10;

    @Override
    public DriveFile describe(long tenantId, String fileId, String actAs) throws IOException {
        try {
            return toDriveFile(writer(tenantId, Optional.of(actAs)).files().get(fileId)
                    .setSupportsAllDrives(true).setFields(DESCRIBE_FIELDS).execute());
        } catch (IOException e) {
            throw translateRead(e, READ_NO_ACCESS_MESSAGE);
        }
    }

    @Override
    public byte[] read(long tenantId, String fileId, Optional<String> exportAs, long maxBytes, String actAs)
            throws IOException {
        try {
            Drive drive = writer(tenantId, Optional.of(actAs));
            try (InputStream in = exportAs.isPresent()
                    ? drive.files().export(fileId, exportAs.get()).executeMediaAsInputStream()
                    : drive.files().get(fileId).setSupportsAllDrives(true).executeMediaAsInputStream()) {
                byte[] bytes = in.readNBytes((int) Math.min(Integer.MAX_VALUE - 8, maxBytes + 1));
                if (bytes.length > maxBytes) {
                    throw new DriveReadException(DriveReadException.TOO_LARGE, READ_TOO_LARGE_MESSAGE);
                }
                return bytes;
            }
        } catch (IOException e) {
            throw translateRead(e, READ_NO_ACCESS_MESSAGE);
        }
    }

    @Override
    public Children listChildren(long tenantId, String folderId, Optional<String> nameContains, int limit,
                                 String actAs) throws IOException {
        try {
            Drive drive = writer(tenantId, Optional.of(actAs));
            String q = inParent(folderId) + " and trashed = false" + nameContains
                    .map(n -> " and name contains '" + n.replace("\\", "\\\\").replace("'", "\\'") + "'")
                    .orElse("");
            List<DriveFile> files = new ArrayList<>();
            int total = 0;
            String pageToken = null;
            int pages = 0;
            do {
                FileList page = drive.files().list()
                        .setQ(q)
                        .setSupportsAllDrives(true)
                        .setIncludeItemsFromAllDrives(true)
                        .setOrderBy("folder,name")
                        .setPageSize(PAGE_SIZE)
                        .setFields(FILE_FIELDS)
                        .setPageToken(pageToken)
                        .execute();
                for (File f : page.getFiles()) {
                    total++;
                    if (files.size() < limit) {
                        files.add(toDriveFile(f));
                    }
                }
                pageToken = page.getNextPageToken();
                pages++;
            } while (pageToken != null && pages < MAX_CHILD_PAGES);
            // More pages than tools0 counts: total is a lower bound, and the list is certainly cut short.
            return new Children(files, total, total > files.size() || pageToken != null);
        } catch (IOException e) {
            throw translateRead(e, READ_NO_ACCESS_MESSAGE);
        }
    }

    @Override
    public String addComment(long tenantId, String fileId, String text, Optional<String> quote, String actAs)
            throws IOException {
        Comment comment = new Comment().setContent(text);
        quote.ifPresent(q -> comment.setQuotedFileContent(
                new Comment.QuotedFileContent().setMimeType("text/plain").setValue(q)));
        try {
            return writer(tenantId, Optional.of(actAs)).comments().create(fileId, comment).setFields("id")
                    .execute().getId();
        } catch (IOException e) {
            throw translateRead(e, COMMENT_NO_ACCESS_MESSAGE);
        }
    }

    /**
     * Drive's refusals of a call made as the person asking, as plain messages: a 401 or a missing scope means Google
     * did not accept tools0's delegated access ({@link #DELEGATION_DENIED_MESSAGE}); a 404 is {@code not_found}; Drive's
     * export size limit {@code too_large}; a file Drive cannot export {@code unsupported}; any other 403
     * {@code no_access} with {@code forbidden}; anything else {@link #NOT_ACCEPTED_PREFIX} and Google's reason code.
     */
    static IOException translateRead(IOException e, String forbidden) {
        if (e instanceof DriveReadException || e instanceof SourceAccessException) {
            return e;
        }
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof HttpResponseException http && http.getStatusCode() == 401) {
                return new SourceAccessException(DELEGATION_DENIED_MESSAGE);
            }
        }
        if (!(e instanceof HttpResponseException http)) {
            return e;
        }
        int status = http.getStatusCode();
        List<String> reasons = reasons(http.getContent());
        if (status == 404) {
            return new DriveReadException(DriveReadException.NOT_FOUND, READ_NOT_FOUND_MESSAGE);
        }
        if (status == 403 && reasons.contains("exportSizeLimitExceeded")) {
            return new DriveReadException(DriveReadException.TOO_LARGE, READ_TOO_LARGE_MESSAGE);
        }
        if (status == 403 && (reasons.contains("insufficientPermissions")
                || reasons.contains("ACCESS_TOKEN_SCOPE_INSUFFICIENT"))) {
            return new SourceAccessException(DELEGATION_DENIED_MESSAGE);
        }
        if (reasons.contains("cannotExportFile") || reasons.contains("fileNotExportable")) {
            return new DriveReadException(DriveReadException.UNSUPPORTED, READ_UNSUPPORTED_MESSAGE);
        }
        if (status == 403) {
            return new DriveReadException(DriveReadException.NO_ACCESS, forbidden);
        }
        String reason = reasons.isEmpty() ? "HTTP " + status : reasons.get(0);
        return new IOException(NOT_ACCEPTED_PREFIX + reason);
    }

    private static DriveItem toDriveItem(File f) {
        return new DriveItem(f.getId(), f.getName(), f.getMimeType(), f.getWebViewLink(), f.getParents());
    }

    private static String inParent(String folderId) {
        return "'" + folderId.replace("\\", "\\\\").replace("'", "\\'") + "' in parents";
    }

    private static DriveFile toDriveFile(File f) {
        User owner = f.getOwners() == null || f.getOwners().isEmpty() ? null : f.getOwners().get(0);
        return new DriveFile(
                f.getId(),
                f.getName(),
                f.getMimeType(),
                f.getModifiedTime() == null ? null : Instant.ofEpochMilli(f.getModifiedTime().getValue()),
                f.getWebViewLink(),
                f.getSize(),
                owner == null ? null : owner.getDisplayName(),
                owner == null ? null : owner.getEmailAddress());
    }

    /**
     * Google rejecting the stored grant (a failed token refresh with invalid_grant, or a 401
     * from the API) becomes the reconnect message. Everything else is passed on unchanged.
     */
    static IOException translate(IOException e) {
        if (e instanceof SourceAccessException) {
            return e;
        }
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof HttpResponseException http && http.getStatusCode() == 401) {
                return new SourceAccessException(RECONNECT_MESSAGE);
            }
            if (t.getMessage() != null && t.getMessage().contains("invalid_grant")) {
                return new SourceAccessException(RECONNECT_MESSAGE);
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return e;
    }

    /**
     * {@link #translate}, then Drive's refusals of a write as plain messages: an insufficient-scope 403 (a
     * read-only grant) becomes {@link #WRITE_SCOPE_MESSAGE}, a 403 {@code insufficientFilePermissions}
     * {@link #NO_PERMISSION_MESSAGE}, a 404 {@link #NOT_FOUND_MESSAGE}, any other HTTP error
     * {@link #NOT_ACCEPTED_PREFIX} and Google's reason code. Never the URL, a token or Google's message.
     */
    static IOException translateWrite(IOException e) {
        return translateWrite(e, false);
    }

    /**
     * As above. {@code delegated}: the call was made as the person asking, so a 401 means Google did not accept the
     * delegated access (the admin has to check the Drive scope) and the wording names that person, not the connected
     * account.
     */
    static IOException translateWrite(IOException e, boolean delegated) {
        if (delegated) {
            for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
                if (t instanceof HttpResponseException http && http.getStatusCode() == 401) {
                    return new SourceAccessException(DELEGATION_DENIED_MESSAGE);
                }
            }
        }
        IOException translated = translate(e);
        if (translated != e || !(e instanceof HttpResponseException http)) {
            return translated;
        }
        int status = http.getStatusCode();
        List<String> reasons = reasons(http.getContent());
        if (status == 403 && (reasons.contains("insufficientPermissions")
                || reasons.contains("ACCESS_TOKEN_SCOPE_INSUFFICIENT"))) {
            return new SourceAccessException(WRITE_SCOPE_MESSAGE);
        }
        if (status == 403 && reasons.contains("insufficientFilePermissions")) {
            return new IOException(delegated ? NO_PERMISSION_AS_USER_MESSAGE : NO_PERMISSION_MESSAGE);
        }
        if (status == 404) {
            return new IOException(delegated ? NOT_FOUND_AS_USER_MESSAGE : NOT_FOUND_MESSAGE);
        }
        String reason = reasons.isEmpty() ? "HTTP " + status : reasons.get(0);
        return new IOException(NOT_ACCEPTED_PREFIX + reason);
    }

    /**
     * Google's reason codes in an error body (whole, or only its {@code error} object), sanitised:
     * {@code error.errors[].reason}, then
     * {@code error.details[].reason}, then {@code error.status}. Empty when there are none.
     */
    private static List<String> reasons(String body) {
        List<String> reasons = new ArrayList<>();
        JsonObject error;
        try {
            JsonElement parsed = JsonParser.parseString(body == null ? "" : body);
            if (!parsed.isJsonObject()) {
                return reasons;
            }
            error = parsed.getAsJsonObject();
            // Google's library keeps only the inner error object as the exception's content.
            if (error.has("error") && error.get("error").isJsonObject()) {
                error = error.getAsJsonObject("error");
            }
        } catch (RuntimeException ex) {
            return reasons;
        }
        for (String list : List.of("errors", "details")) {
            JsonElement items = error.get(list);
            if (items != null && items.isJsonArray()) {
                for (JsonElement item : items.getAsJsonArray()) {
                    if (item.isJsonObject()) {
                        addReason(reasons, item.getAsJsonObject().get("reason"));
                    }
                }
            }
        }
        addReason(reasons, error.get("status"));
        return reasons;
    }

    private static void addReason(List<String> reasons, JsonElement value) {
        if (value != null && value.isJsonPrimitive()) {
            String code = value.getAsString().replaceAll("[^A-Za-z0-9_]", "");
            if (!code.isEmpty() && !reasons.contains(code)) {
                reasons.add(code);
            }
        }
    }

    /** The client for a write: as the person asking when {@code actAs} is given, else the connected account. */
    private Drive writer(long tenantId, Optional<String> actAs) throws IOException {
        if (actAs.isEmpty()) {
            return drive(tenantId);
        }
        String subject = actAs.get();
        HttpRequestInitializer asUser = request -> {
            request.getHeaders().setAuthorization("Bearer " + delegation.token(tenantId, subject));
            request.setConnectTimeout(CONNECT_TIMEOUT_MS);
            request.setReadTimeout(READ_TIMEOUT_MS);
        };
        Drive.Builder builder = new Drive.Builder(new NetHttpTransport(), GsonFactory.getDefaultInstance(), asUser)
                .setApplicationName("tools0");
        if (driveRootUrl != null) {
            builder.setRootUrl(driveRootUrl);
        }
        return builder.build();
    }

    /** The API client for the tenant's current stored grant. */
    private Drive drive(long tenantId) throws IOException {
        Optional<SourceCredential> stored = connection.credential(tenantId);
        if (stored.isEmpty()) {
            sessions.remove(tenantId);
            throw new SourceAccessException(NOT_CONNECTED_MESSAGE);
        }
        String encrypted = stored.get().encryptedRefreshToken();
        Session session = sessions.get(tenantId);
        if (session == null || !session.encryptedRefreshToken().equals(encrypted)) {
            session = new Session(encrypted, build(encrypted));
            sessions.put(tenantId, session);
        }
        return session.drive();
    }

    private Drive build(String encryptedRefreshToken) throws IOException {
        if (google == null || !google.configured() || !cipher.available()) {
            throw new SourceAccessException("Google Drive setup is incomplete. See the Sources page.");
        }
        String refreshToken;
        try {
            refreshToken = cipher.decrypt(encryptedRefreshToken);
        } catch (IllegalArgumentException e) {
            throw new SourceAccessException("The stored Google sign-in cannot be read with the current "
                    + "TOOLS0_ENCRYPTION_KEY. Reconnect Google Drive on the Sources page.");
        }
        UserCredentials.Builder user = UserCredentials.newBuilder()
                .setClientId(google.oauthClientId().trim())
                .setClientSecret(google.oauthClientSecret().trim())
                .setRefreshToken(refreshToken);
        if (tokenServerUri != null) {
            user.setTokenServerUri(tokenServerUri);
        }
        UserCredentials credentials = user.build();
        HttpCredentialsAdapter auth = new HttpCredentialsAdapter(credentials);
        HttpRequestInitializer withTimeouts = request -> {
            auth.initialize(request);
            request.setConnectTimeout(CONNECT_TIMEOUT_MS);
            request.setReadTimeout(READ_TIMEOUT_MS);
        };
        Drive.Builder drive = new Drive.Builder(new NetHttpTransport(), GsonFactory.getDefaultInstance(),
                withTimeouts).setApplicationName("tools0");
        if (driveRootUrl != null) {
            drive.setRootUrl(driveRootUrl);
        }
        return drive.build();
    }
}
