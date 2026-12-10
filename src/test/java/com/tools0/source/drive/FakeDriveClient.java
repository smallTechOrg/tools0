package com.tools0.source.drive;

import com.tools0.source.Folder;
import com.tools0.source.SourceAccessException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * An in-memory Drive: folders in a tree, files inside folders. Records which files were
 * fetched, which writes were accepted and how often it was called at all.
 */
public class FakeDriveClient implements DriveClient {

    /** Where {@link #put} places files unless told otherwise. */
    public static final String MAIN = "main";
    /** Parent of folders that other people shared with the account. */
    public static final String SHARED_WITH_ME = "shared-with-me";

    public final Map<String, DriveFile> files = new LinkedHashMap<>();
    public final Map<String, byte[]> contents = new LinkedHashMap<>();
    public final Set<String> failingIds = new HashSet<>();
    public final List<String> fetched = new ArrayList<>();
    public List<String> lastFolderIds;
    public boolean listingFails;
    /** Google no longer accepts the grant. */
    public boolean revoked;
    public int calls;
    /** When set, listing files waits here until released. */
    public CountDownLatch holdListing;
    /** The grant is read-only: the write methods throw {@link GoogleDriveClient#WRITE_SCOPE_MESSAGE}. */
    public boolean readOnlyGrant;
    /** One entry per accepted write: {@code create:<mimeType>:<name>}, {@code copy:<fileId>}, {@code move:<fileId>:<newParentId>}. */
    public final List<String> writes = new ArrayList<>();
    /** The text each created Doc started with, by its new id. */
    public final Map<String, DriveClient.DocText> docTexts = new LinkedHashMap<>();

    /** Who each write acted as: the delegated email, or "oauth" for the connected account. */
    public final List<String> actors = new ArrayList<>();
    /** When set, a write made as a person is refused with this message (delegation not approved). */
    public volatile DelegationRefusal delegationRefusal;
    /** Files visible only to these actors (an email, or "oauth"): anyone else gets "not found". */
    public final Map<String, Set<String>> sharedOnlyWith = new HashMap<>();
    /** The owner of each file a write created: the delegated email, or "oauth". */
    public final Map<String, String> owners = new LinkedHashMap<>();

    public record DelegationRefusal(String message) {}

    private final Map<String, String> fileParent = new HashMap<>();
    private final Map<String, Folder> folders = new LinkedHashMap<>();
    private final Map<String, String> folderParent = new HashMap<>();
    private final Map<String, Folder> drives = new LinkedHashMap<>();
    private int nextId;

    public FakeDriveClient() {
        reset();
    }

    public void reset() {
        files.clear();
        contents.clear();
        failingIds.clear();
        fetched.clear();
        fileParent.clear();
        folders.clear();
        folderParent.clear();
        drives.clear();
        lastFolderIds = null;
        listingFails = false;
        revoked = false;
        calls = 0;
        holdListing = null;
        readOnlyGrant = false;
        writes.clear();
        actors.clear();
        sharedOnlyWith.clear();
        uploads.clear();
        uploadTypes.clear();
        owners.clear();
        delegationRefusal = null;
        docTexts.clear();
        reads.clear();
        comments.clear();
        tooLargeToExport.clear();
        noComment.clear();
        exports.clear();
        nextId = 0;
        folder(MAIN, "Main", MY_DRIVE);
    }

    public void folder(String id, String name, String parentId) {
        folders.put(id, new Folder(id, name));
        folderParent.put(id, parentId);
    }

    public void sharedDrive(String id, String name) {
        drives.put(id, new Folder(id, name));
    }

    public void put(String id, String name, String mimeType, Instant modifiedTime, String content) {
        put(id, name, mimeType, modifiedTime, content.getBytes(StandardCharsets.UTF_8), null);
    }

    public void put(String id, String name, String mimeType, Instant modifiedTime, byte[] content, Long size) {
        putIn(MAIN, id, name, mimeType, modifiedTime, content, size);
    }

    public void putIn(String folderId, String id, String name, String mimeType, Instant modifiedTime,
                      String content) {
        putIn(folderId, id, name, mimeType, modifiedTime, content.getBytes(StandardCharsets.UTF_8), null);
    }

    public void putIn(String folderId, String id, String name, String mimeType, Instant modifiedTime,
                      byte[] content, Long size) {
        files.put(id, new DriveFile(id, name, mimeType, modifiedTime, "https://drive.example/" + id, size,
                "Asha Rao", "asha@example.com"));
        contents.put(id, content);
        fileParent.put(id, folderId);
    }

    public void remove(String id) {
        files.remove(id);
        contents.remove(id);
        fileParent.remove(id);
    }

    @Override
    public List<DriveFile> listFiles(long tenantId, List<String> folderIds) throws IOException {
        lastFolderIds = folderIds;
        if (folderIds.isEmpty()) {
            return List.of();
        }
        called();
        if (holdListing != null) {
            try {
                holdListing.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (listingFails) {
            throw new IOException("Drive is unreachable");
        }
        return files.values().stream().filter(f -> under(fileParent.get(f.id()), folderIds)).toList();
    }

    @Override
    public byte[] fetchContent(long tenantId, DriveFile file) throws IOException {
        called();
        fetched.add(file.id());
        if (failingIds.contains(file.id())) {
            throw new IOException("boom");
        }
        return contents.get(file.id());
    }

    @Override
    public List<Folder> childFolders(long tenantId, String parentId) throws IOException {
        called();
        return folders.values().stream()
                .filter(f -> parentId.equals(folderParent.get(f.id())))
                .sorted(Comparator.comparing(Folder::name))
                .toList();
    }

    @Override
    public List<Folder> sharedWithMe(long tenantId) throws IOException {
        return childFolders(tenantId, SHARED_WITH_ME);
    }

    @Override
    public List<Folder> sharedDrives(long tenantId) throws IOException {
        called();
        return new ArrayList<>(drives.values());
    }

    @Override
    public int countIndexableFiles(long tenantId, String folderId, int cap) throws IOException {
        called();
        long count = files.values().stream()
                .filter(f -> under(fileParent.get(f.id()), List.of(folderId)))
                .filter(f -> DriveText.indexable(f.mimeType(), f.size()))
                .count();
        return (int) Math.min(count, cap);
    }

    /** The parent of a file or folder, null when unknown. */
    public String parentOf(String id) {
        return fileParent.containsKey(id) ? fileParent.get(id) : folderParent.get(id);
    }

    @Override
    public DriveItem createFile(long tenantId, String name, String mimeType, Optional<String> parentId,
                                Optional<DocText> docText, Optional<String> actAs) throws IOException {
        if (!Set.of(DriveText.GOOGLE_DOC, DriveText.GOOGLE_SHEET, DriveText.GOOGLE_SLIDES, DriveText.FOLDER)
                .contains(mimeType)) {
            throw new IllegalArgumentException("Cannot create a file of type " + mimeType);
        }
        if (docText.isPresent() && !DriveText.GOOGLE_DOC.equals(mimeType)) {
            throw new IllegalArgumentException("Only a Google Doc can start with text");
        }
        writeCalled(actAs);
        String parent = parentId.orElse(MY_DRIVE);
        requireFolder(parent);
        String id = newId();
        if (DriveText.FOLDER.equals(mimeType)) {
            folder(id, name, parent);
        } else {
            putIn(parent, id, name, mimeType, Instant.now(), docText.map(DocText::text).orElse(""));
        }
        docText.ifPresent(text -> docTexts.put(id, text));
        owners.put(id, actAs.orElse("oauth"));
        writes.add("create:" + mimeType + ":" + name);
        return new DriveItem(id, name, mimeType, link(id), List.of(parent));
    }

    /** The bytes and media type of each uploaded file, by its new id. */
    public final Map<String, byte[]> uploads = new LinkedHashMap<>();
    public final Map<String, String> uploadTypes = new LinkedHashMap<>();

    @Override
    public DriveItem uploadFile(long tenantId, String name, String mediaType, byte[] content,
                                Optional<String> convertTo, Optional<String> parentId, Optional<String> actAs)
            throws IOException {
        writeCalled(actAs);
        String parent = parentId.orElse(MY_DRIVE);
        requireFolder(parent);
        String id = newId();
        String mime = convertTo.orElse(mediaType);
        putIn(parent, id, name, mime, Instant.now(), content, (long) content.length);
        uploads.put(id, content);
        uploadTypes.put(id, mediaType);
        owners.put(id, actAs.orElse("oauth"));
        writes.add("upload:" + mime + ":" + name);
        return new DriveItem(id, name, mime, link(id), List.of(parent));
    }

    @Override
    public DriveItem copyFile(long tenantId, String fileId, Optional<String> newName, Optional<String> parentId,
                              Optional<String> actAs) throws IOException {
        writeCalled(actAs);
        if (folders.containsKey(fileId)) {
            throw new IOException(GoogleDriveClient.NOT_ACCEPTED_PREFIX + "fileNotCopyable");
        }
        DriveFile original = files.get(fileId);
        Set<String> only = sharedOnlyWith.get(fileId);
        if (original == null || only != null && !only.contains(actAs.orElse("oauth"))) {
            throw new IOException(GoogleDriveClient.NOT_FOUND_MESSAGE);
        }
        if (parentId.isPresent()) {
            requireFolder(parentId.get());
        }
        String parent = parentId.orElse(fileParent.get(fileId));
        String id = newId();
        String name = newName.orElse("Copy of " + original.name());
        putIn(parent, id, name, original.mimeType(), Instant.now(), contents.get(fileId), original.size());
        owners.put(id, actAs.orElse("oauth"));
        writes.add("copy:" + fileId);
        return new DriveItem(id, name, original.mimeType(), link(id), List.of(parent));
    }

    @Override
    public DriveItem moveFile(long tenantId, String fileId, String newParentId, Optional<String> actAs)
            throws IOException {
        writeCalled(actAs);
        requireFolder(newParentId);
        DriveItem moved;
        if (files.containsKey(fileId)) {
            DriveFile file = files.get(fileId);
            fileParent.put(fileId, newParentId);
            moved = new DriveItem(fileId, file.name(), file.mimeType(), file.webViewLink(), List.of(newParentId));
        } else if (folders.containsKey(fileId)) {
            folderParent.put(fileId, newParentId);
            moved = new DriveItem(fileId, folders.get(fileId).name(), DriveText.FOLDER, link(fileId),
                    List.of(newParentId));
        } else {
            throw new IOException(GoogleDriveClient.NOT_FOUND_MESSAGE);
        }
        writes.add("move:" + fileId + ":" + newParentId);
        return moved;
    }

    /** One entry per read as a person: {@code describe:<id>}, {@code read:<id>:<exportAs or stored>}, {@code list:<id>}. */
    public final List<String> reads = new ArrayList<>();
    /** Comments added: fileId, text, quote (or null), who. */
    public record AddedComment(String fileId, String text, String quote, String actAs) {}
    public final List<AddedComment> comments = new ArrayList<>();
    /** Files that cannot be exported (Drive's export size limit): reading them gives too_large. */
    public final Set<String> tooLargeToExport = new HashSet<>();
    /** Files the caller may see but not comment on. */
    public final Set<String> noComment = new HashSet<>();
    /** Bytes an export returns, by file id (a Sheet exported as a workbook); else the stored content. */
    public final Map<String, byte[]> exports = new HashMap<>();

    private void readCalled(String fileId, String actAs) throws IOException {
        called();
        actors.add(actAs);
        DelegationRefusal refusal = delegationRefusal;
        if (refusal != null) {
            throw new SourceAccessException(refusal.message());
        }
        Set<String> only = sharedOnlyWith.get(fileId);
        boolean known = files.containsKey(fileId) || folders.containsKey(fileId) || MY_DRIVE.equals(fileId);
        if (!known || only != null && !only.contains(actAs)) {
            throw new DriveReadException(DriveReadException.NOT_FOUND, GoogleDriveClient.READ_NOT_FOUND_MESSAGE);
        }
    }

    @Override
    public DriveFile describe(long tenantId, String fileId, String actAs) throws IOException {
        readCalled(fileId, actAs);
        reads.add("describe:" + fileId);
        if (files.containsKey(fileId)) {
            return files.get(fileId);
        }
        String name = MY_DRIVE.equals(fileId) ? "My Drive" : folders.get(fileId).name();
        return new DriveFile(fileId, name, DriveText.FOLDER, null, link(fileId), null, "Asha Rao",
                "asha@example.com");
    }

    @Override
    public byte[] read(long tenantId, String fileId, Optional<String> exportAs, long maxBytes, String actAs)
            throws IOException {
        readCalled(fileId, actAs);
        reads.add("read:" + fileId + ":" + exportAs.orElse("stored"));
        if (tooLargeToExport.contains(fileId)) {
            throw new DriveReadException(DriveReadException.TOO_LARGE, GoogleDriveClient.READ_TOO_LARGE_MESSAGE);
        }
        byte[] bytes = exportAs.isPresent() && exports.containsKey(fileId) ? exports.get(fileId) : contents.get(fileId);
        if (bytes != null && bytes.length > maxBytes) {
            throw new DriveReadException(DriveReadException.TOO_LARGE, GoogleDriveClient.READ_TOO_LARGE_MESSAGE);
        }
        return bytes;
    }

    @Override
    public Children listChildren(long tenantId, String folderId, Optional<String> nameContains, int limit,
                                 String actAs) throws IOException {
        readCalled(folderId, actAs);
        reads.add("list:" + folderId);
        List<DriveFile> all = new ArrayList<>();
        folders.values().stream().filter(f -> folderId.equals(folderParent.get(f.id())))
                .sorted(Comparator.comparing(Folder::name))
                .forEach(f -> all.add(new DriveFile(f.id(), f.name(), DriveText.FOLDER, null, link(f.id()), null,
                        "Asha Rao", "asha@example.com")));
        files.values().stream().filter(f -> folderId.equals(fileParent.get(f.id())))
                .filter(f -> !sharedOnlyWith.containsKey(f.id()) || sharedOnlyWith.get(f.id()).contains(actAs))
                .sorted(Comparator.comparing(DriveFile::name))
                .forEach(all::add);
        List<DriveFile> matching = all.stream()
                .filter(f -> nameContains.map(n -> f.name().toLowerCase().contains(n.toLowerCase())).orElse(true))
                .toList();
        List<DriveFile> page = matching.subList(0, Math.min(limit, matching.size()));
        return new Children(page, matching.size(), matching.size() > page.size());
    }

    @Override
    public String addComment(long tenantId, String fileId, String text, Optional<String> quote, String actAs)
            throws IOException {
        readCalled(fileId, actAs);
        if (noComment.contains(fileId)) {
            throw new DriveReadException(DriveReadException.NO_ACCESS, GoogleDriveClient.COMMENT_NO_ACCESS_MESSAGE);
        }
        comments.add(new AddedComment(fileId, text, quote.orElse(null), actAs));
        return "AAAA" + comments.size();
    }

    private void writeCalled(Optional<String> actAs) throws IOException {
        called();
        actors.add(actAs.orElse("oauth"));
        DelegationRefusal refusal = delegationRefusal;
        if (actAs.isPresent() && refusal != null) {
            throw new SourceAccessException(refusal.message());
        }
        if (readOnlyGrant) {
            throw new SourceAccessException(GoogleDriveClient.WRITE_SCOPE_MESSAGE);
        }
    }

    /** {@link #MY_DRIVE}, a known folder or a shared drive; anything else is not found. */
    private void requireFolder(String id) throws IOException {
        if (!MY_DRIVE.equals(id) && !folders.containsKey(id) && !drives.containsKey(id)) {
            throw new IOException(GoogleDriveClient.NOT_FOUND_MESSAGE);
        }
    }

    private String newId() {
        return "new-" + ++nextId;
    }

    private static String link(String id) {
        return "https://drive.example/" + id;
    }

    private void called() throws IOException {
        calls++;
        if (revoked) {
            throw new SourceAccessException(GoogleDriveClient.RECONNECT_MESSAGE);
        }
    }

    /** True when the folder is one of the given folders or lies below one. */
    private boolean under(String folderId, List<String> roots) {
        for (String id = folderId; id != null; id = folderParent.get(id)) {
            if (roots.contains(id)) {
                return true;
            }
        }
        return false;
    }
}
