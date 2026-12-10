package com.tools0.source.drive;

import com.tools0.source.Folder;
import java.io.IOException;
import java.util.List;
import java.util.Optional;

/**
 * The network edge to Google Drive, acting as the Google account the tenant's admin
 * connected. Tests substitute a fake. Every method throws
 * {@link com.tools0.source.SourceAccessException} when Drive is not connected or Google
 * rejects the stored grant; the write methods also when the grant is read-only
 * ({@link GoogleDriveClient#WRITE_SCOPE_MESSAGE}).
 */
public interface DriveClient {

    /** The parent id that means the top of the connected account's My Drive. */
    String MY_DRIVE = "root";

    /** Media type of plain text a new Google Doc starts with. */
    String PLAIN_TEXT = "text/plain";
    /** Media type of markdown a new Google Doc starts with. */
    String MARKDOWN = "text/markdown";

    /** Text a new Google Doc starts with. mediaType is PLAIN_TEXT or MARKDOWN; Drive converts it into the Doc. */
    record DocText(String mediaType, String text) {}

    /**
     * Every non-trashed file under the given folders, recursively. An id may also be a
     * shared drive. Folders themselves are walked, not returned. A file reachable twice is
     * returned once. No folders: no files, and Drive is not called.
     */
    List<DriveFile> listFiles(long tenantId, List<String> folderIds) throws IOException;

    /**
     * The file's content: Google Docs, Sheets and Slides are exported in the format given by
     * {@link DriveText#exportMimeType}, everything else is downloaded as stored.
     */
    byte[] fetchContent(long tenantId, DriveFile file) throws IOException;

    /** The folders directly inside a folder or shared drive, by name. {@link #MY_DRIVE} is the top of My Drive. */
    List<Folder> childFolders(long tenantId, String parentId) throws IOException;

    /** Folders other people have shared with the connected account. */
    List<Folder> sharedWithMe(long tenantId) throws IOException;

    /** Shared drives the connected account is a member of. */
    List<Folder> sharedDrives(long tenantId) throws IOException;

    /**
     * How many files under the folder (recursively) tools0 would index. Stops walking once
     * {@code cap} is reached and returns {@code cap}.
     */
    int countIndexableFiles(long tenantId, String folderId, int cap) throws IOException;

    /**
     * Creates a Google Doc, Sheet, Slides file or folder. mimeType is DriveText.GOOGLE_DOC, GOOGLE_SHEET,
     * GOOGLE_SLIDES or FOLDER (anything else: IllegalArgumentException). parentId empty: the top of My Drive.
     * docText only with GOOGLE_DOC (else IllegalArgumentException). actAs: the person to act as through domain-wide
     * delegation (they own the file); empty: the connected account.
     */
    DriveItem createFile(long tenantId, String name, String mimeType, Optional<String> parentId,
                         Optional<DocText> docText, Optional<String> actAs) throws IOException;

    /**
     * Copies one file. newName empty: Drive's default name. parentId empty: the original's folder. actAs as for
     * {@link #createFile}.
     */
    DriveItem copyFile(long tenantId, String fileId, Optional<String> newName, Optional<String> parentId,
                       Optional<String> actAs) throws IOException;

    /** Moves a file or folder into newParentId, out of all its current folders. Returns the moved item. */
    DriveItem moveFile(long tenantId, String fileId, String newParentId, Optional<String> actAs) throws IOException;

    /**
     * Uploads a file's bytes as a new Drive file with a resumable upload (any size up to the caller's cap). {@code mediaType} is the type of the bytes.
     * {@code convertTo} is DriveText.GOOGLE_DOC, GOOGLE_SHEET or GOOGLE_SLIDES to have Drive convert the upload into
     * that Google format (else the file keeps its format). parentId empty: the top of My Drive. actAs as for
     * {@link #createFile}.
     */
    DriveItem uploadFile(long tenantId, String name, String mediaType, byte[] content, Optional<String> convertTo,
                         Optional<String> parentId, Optional<String> actAs) throws IOException;

    /** One page of a folder's direct children: at most the limit asked for, with the count of all of them. */
    record Children(List<DriveFile> files, int total, boolean truncated) {}

    /**
     * One file's metadata, read as {@code actAs} (domain-wide delegation; there is no fallback to the connected
     * account, so a person only ever sees what their own Google account can). Throws {@link DriveReadException}
     * ({@code not_found}, {@code no_access}) when Drive refuses.
     */
    DriveFile describe(long tenantId, String fileId, String actAs) throws IOException;

    /**
     * A file's bytes as {@code actAs}: exported as {@code exportAs} when given (Google Docs, Sheets, Slides), else
     * downloaded as stored. More than {@code maxBytes}: {@link DriveReadException} {@code too_large}, as is Drive's
     * own export size limit.
     */
    byte[] read(long tenantId, String fileId, Optional<String> exportAs, long maxBytes, String actAs)
            throws IOException;

    /**
     * The direct children (files and folders, not trashed) of a folder as {@code actAs}, folders first, then by name.
     * {@code nameContains}: only names containing it (Drive's {@code name contains}). At most {@code limit} come
     * back; {@code total} counts every match.
     */
    Children listChildren(long tenantId, String folderId, Optional<String> nameContains, int limit, String actAs)
            throws IOException;

    /**
     * Adds a comment to a file as {@code actAs}; {@code quote}, when given, is the text it is about. Returns the new
     * comment's id. Throws {@link DriveReadException} {@code no_access} when the person may not comment.
     */
    String addComment(long tenantId, String fileId, String text, Optional<String> quote, String actAs)
            throws IOException;

    /** {@link #createFile} as the connected account. */
    default DriveItem createFile(long tenantId, String name, String mimeType, Optional<String> parentId,
                                 Optional<DocText> docText) throws IOException {
        return createFile(tenantId, name, mimeType, parentId, docText, Optional.empty());
    }

    /** {@link #copyFile} as the connected account. */
    default DriveItem copyFile(long tenantId, String fileId, Optional<String> newName, Optional<String> parentId)
            throws IOException {
        return copyFile(tenantId, fileId, newName, parentId, Optional.empty());
    }

    /** {@link #moveFile} as the connected account. */
    default DriveItem moveFile(long tenantId, String fileId, String newParentId) throws IOException {
        return moveFile(tenantId, fileId, newParentId, Optional.empty());
    }
}
