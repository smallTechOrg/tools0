package com.tools0.source.drive;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tools0.IntegrationTest;
import com.tools0.crypto.TokenCipher;
import com.tools0.knowledge.DocumentStore;
import com.tools0.source.Folder;
import com.tools0.source.SourceAccessException;
import com.tools0.source.SourceCredentialRepository;
import com.tools0.source.gmail.FakeTokenSource;
import com.tools0.source.gmail.GmailConnection;
import com.tools0.source.gmail.GmailKey;
import com.tools0.source.gmail.HttpGmailClient;
import com.tools0.source.gmail.TestKeys;
import com.tools0.source.SourceRepository;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * The real Drive client (Google's API and auth libraries included) against a local
 * stand-in for Google's token endpoint and the Drive v3 API. Proves what is sent and how
 * answers and refusals are handled; it cannot prove how Google itself answers.
 */
class GoogleDriveClientHttpTest extends IntegrationTest {

    private static final String FOLDER = "application/vnd.google-apps.folder";

    @Autowired
    SourceRepository sources;

    @Autowired
    SourceCredentialRepository credentials;

    @Autowired
    DocumentStore store;

    HttpServer google;
    DriveConnection connection;
    GoogleDriveClient client;

    /** Refresh tokens presented at the token endpoint, in order. */
    final List<String> refreshTokens = new ArrayList<>();
    final List<Map<String, String>> tokenForms = new ArrayList<>();
    /** Query parameters of each files.list call. */
    final List<Map<String, String>> fileQueries = new ArrayList<>();
    final List<String> authorizations = new ArrayList<>();
    /** files.list answers by the "q" (plus "|" and the page token, when there is one). */
    final Map<String, String> fileAnswers = new LinkedHashMap<>();
    boolean grantRevoked;
    boolean apiSays401;

    /** One request to Drive other than files.list. {@code method} honours X-HTTP-Method-Override. */
    record Call(String method, String path, Map<String, String> query, String contentType, String body) {}

    /** Every write, get and upload request, in order. */
    final List<Call> calls = new ArrayList<>();
    /** Answers by method and path ("PATCH /drive/v3/files/f1"); otherwise 200 with {@link #item}. */
    final Map<String, String> answers = new LinkedHashMap<>();
    final Map<String, Integer> statuses = new LinkedHashMap<>();
    /** Resumable uploads: the Content-Range of each PUT and every byte received. */
    final List<String> sessionPuts = new ArrayList<>();
    final java.io.ByteArrayOutputStream sessionBytes = new java.io.ByteArrayOutputStream();

    @BeforeEach
    void start() throws IOException {
        google = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        google.createContext("/token", exchange -> {
            Map<String, String> form = form(new String(exchange.getRequestBody().readAllBytes(),
                    StandardCharsets.UTF_8));
            tokenForms.add(form);
            refreshTokens.add(form.get("refresh_token"));
            if (grantRevoked) {
                respond(exchange, 400, "{\"error\": \"invalid_grant\", "
                        + "\"error_description\": \"Token has been expired or revoked.\"}");
            } else {
                respond(exchange, 200, "{\"access_token\": \"at-" + refreshTokens.size()
                        + "\", \"expires_in\": 3599, \"token_type\": \"Bearer\"}");
            }
        });
        google.createContext("/drive/v3/files", exchange -> {
            authorizations.add(exchange.getRequestHeaders().getFirst("Authorization"));
            if (apiSays401) {
                respond(exchange, 401, "{\"error\": {\"code\": 401, \"message\": \"Invalid Credentials\"}}");
                return;
            }
            Map<String, String> query = form(exchange.getRequestURI().getRawQuery());
            if (!exchange.getRequestMethod().equals("GET")
                    || !exchange.getRequestURI().getPath().equals("/drive/v3/files")) {
                answer(exchange, query);
                return;
            }
            fileQueries.add(query);
            String key = query.get("q") + (query.containsKey("pageToken") ? "|" + query.get("pageToken") : "");
            respond(exchange, 200, fileAnswers.getOrDefault(key, "{\"files\": []}"));
        });
        google.createContext("/upload/drive/v3/files", exchange -> {
            Map<String, String> query = form(exchange.getRequestURI().getRawQuery());
            if ("resumable".equals(query.get("uploadType")) && exchange.getRequestMethod().equals("POST")) {
                // Step 1 of a resumable upload: the metadata comes in, a session URI goes back.
                authorizations.add(exchange.getRequestHeaders().getFirst("Authorization"));
                byte[] raw = exchange.getRequestBody().readAllBytes();
                if ("gzip".equals(exchange.getRequestHeaders().getFirst("Content-Encoding"))) {
                    raw = new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(raw)).readAllBytes();
                }
                calls.add(new Call("POST", exchange.getRequestURI().getPath(), query,
                        exchange.getRequestHeaders().getFirst("Content-Type"), new String(raw, StandardCharsets.UTF_8)));
                sessionBytes.reset();
                exchange.getResponseHeaders().add("Location", "http://127.0.0.1:" + google.getAddress().getPort()
                        + "/upload-session/s1");
                exchange.sendResponseHeaders(200, -1);
                exchange.close();
                return;
            }
            answer(exchange, query);
        });
        google.createContext("/upload-session", exchange -> {
            // Step 2: the bytes, in as many PUTs as the client makes. 308 until the last one.
            authorizations.add(exchange.getRequestHeaders().getFirst("Authorization"));
            String range = exchange.getRequestHeaders().getFirst("Content-Range");
            sessionPuts.add(range);
            byte[] chunk = exchange.getRequestBody().readAllBytes();
            sessionBytes.write(chunk, 0, chunk.length);
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("bytes (\\d+)-(\\d+)/(\\d+)").matcher(range);
            if (m.matches() && Long.parseLong(m.group(2)) + 1 < Long.parseLong(m.group(3))) {
                exchange.getResponseHeaders().add("Range", "bytes=0-" + m.group(2));
                exchange.sendResponseHeaders(308, -1);
                exchange.close();
                return;
            }
            respond(exchange, 200, answers.getOrDefault("PUT /upload-session", "{}"));
        });
        // Exports and downloads (alt=media) may go to the "download" path of the API; answered like the rest.
        google.createContext("/download/drive/v3/files", exchange -> answer(exchange,
                form(exchange.getRequestURI().getRawQuery())));
        google.createContext("/drive/v3/drives", exchange -> respond(exchange, 200,
                "{\"drives\": [{\"id\": \"0ACompany\", \"name\": \"Company\"}]}"));
        google.start();
        String base = "http://127.0.0.1:" + google.getAddress().getPort();

        TokenCipher cipher = new TokenCipher(DriveTestSetup.ENCRYPTION_KEY);
        connection = new DriveConnection(DriveTestSetup.props(), cipher, sources, credentials, store);
        client = new GoogleDriveClient(DriveTestSetup.props(), connection, cipher, null, base + "/",
                URI.create(base + "/token"));
        connection.connect(tenant.id(), "asha@example.com", "refresh-token-1");
    }

    @AfterEach
    void stop() {
        google.stop(0);
    }

    @Test
    void listsOnlyInsideTheChosenFoldersRecursivelyAcrossPagesWithSharedDriveSupport() throws IOException {
        fileAnswers.put("'top' in parents and trashed = false", """
                {"nextPageToken": "page2", "files": [
                  {"id": "doc1", "name": "Leave policy", "mimeType": "application/vnd.google-apps.document",
                   "modifiedTime": "2026-03-01T09:00:00.123Z", "webViewLink": "https://docs.example/doc1",
                   "owners": [{"displayName": "Asha Rao", "emailAddress": "asha@example.com"}]},
                  {"id": "sub", "name": "Sub", "mimeType": "%s"}]}
                """.formatted(FOLDER));
        fileAnswers.put("'top' in parents and trashed = false|page2", """
                {"files": [{"id": "pdf1", "name": "Handbook.pdf", "mimeType": "application/pdf", "size": "1234"}]}
                """);
        fileAnswers.put("'sub' in parents and trashed = false", """
                {"files": [{"id": "txt1", "name": "notes.txt", "mimeType": "text/plain", "size": "5"},
                           {"id": "doc1", "name": "Leave policy", "mimeType": "application/vnd.google-apps.document"},
                           {"id": "top", "name": "Loop", "mimeType": "%s"}]}
                """.formatted(FOLDER));

        List<DriveFile> files = client.listFiles(tenant.id(), List.of("top"));

        assertThat(files).extracting(DriveFile::id).containsExactly("doc1", "pdf1", "txt1");
        DriveFile doc = files.get(0);
        assertThat(doc.name()).isEqualTo("Leave policy");
        assertThat(doc.modifiedTime()).isEqualTo(java.time.Instant.parse("2026-03-01T09:00:00.123Z"));
        assertThat(doc.webViewLink()).isEqualTo("https://docs.example/doc1");
        assertThat(doc.ownerName()).isEqualTo("Asha Rao");
        assertThat(doc.ownerEmail()).isEqualTo("asha@example.com");
        assertThat(doc.size()).isNull();
        assertThat(files.get(1).size()).isEqualTo(1234L);

        // Every query is scoped to a parent folder: nothing outside the chosen folder is asked for.
        assertThat(fileQueries).hasSize(3);
        assertThat(fileQueries).allSatisfy(q -> {
            assertThat(q.get("q")).matches("'(top|sub)' in parents and trashed = false");
            assertThat(q.get("supportsAllDrives")).isEqualTo("true");
            assertThat(q.get("includeItemsFromAllDrives")).isEqualTo("true");
        });
        // Signed in with the stored refresh token and the OAuth client, then a bearer token on each call.
        assertThat(tokenForms).hasSize(1);
        assertThat(tokenForms.get(0)).containsEntry("grant_type", "refresh_token")
                .containsEntry("refresh_token", "refresh-token-1")
                .containsEntry("client_id", DriveTestSetup.CLIENT_ID)
                .containsEntry("client_secret", DriveTestSetup.CLIENT_SECRET);
        assertThat(authorizations).containsOnly("Bearer at-1");
    }

    @Test
    void countsIndexableFilesAndStopsAtTheCap() throws IOException {
        fileAnswers.put("'top' in parents and trashed = false", """
                {"files": [
                  {"id": "a", "mimeType": "text/plain", "size": "5"},
                  {"id": "b", "mimeType": "application/vnd.google-apps.spreadsheet"},
                  {"id": "img", "mimeType": "image/png", "size": "5"},
                  {"id": "huge", "mimeType": "application/pdf", "size": "20971521"},
                  {"id": "sub", "mimeType": "%s"}]}
                """.formatted(FOLDER));
        fileAnswers.put("'sub' in parents and trashed = false",
                "{\"files\": [{\"id\": \"c\", \"mimeType\": \"application/pdf\", \"size\": \"9\"}]}");

        assertThat(client.countIndexableFiles(tenant.id(), "top", 2000)).isEqualTo(3);

        fileQueries.clear();
        assertThat(client.countIndexableFiles(tenant.id(), "top", 2)).isEqualTo(2);
        // The cap was reached in the first folder, so the sub-folder was never opened.
        assertThat(fileQueries).hasSize(1);
    }

    @Test
    void browsesChildFoldersSharedFoldersAndSharedDrives() throws IOException {
        String isFolder = "mimeType = '" + FOLDER + "' and trashed = false";
        fileAnswers.put("'root' in parents and " + isFolder,
                "{\"files\": [{\"id\": \"hr\", \"name\": \"HR\"}, {\"id\": \"ops\", \"name\": \"Ops\"}]}");
        fileAnswers.put("sharedWithMe = true and " + isFolder,
                "{\"files\": [{\"id\": \"fin\", \"name\": \"Finance\"}]}");
        fileAnswers.put("'it\\'s' in parents and " + isFolder, "{\"files\": []}");

        assertThat(client.childFolders(tenant.id(), DriveClient.MY_DRIVE))
                .containsExactly(new Folder("hr", "HR"), new Folder("ops", "Ops"));
        assertThat(client.sharedWithMe(tenant.id())).containsExactly(new Folder("fin", "Finance"));
        assertThat(client.sharedDrives(tenant.id())).containsExactly(new Folder("0ACompany", "Company"));
        // A quote in an id cannot break out of the query.
        assertThat(client.childFolders(tenant.id(), "it's")).isEmpty();
        assertThat(fileQueries).extracting(q -> q.get("q")).contains("'it\\'s' in parents and " + isFolder);
        assertThat(fileQueries).allSatisfy(q -> assertThat(q.get("orderBy")).isEqualTo("name"));
    }

    @Test
    void aRevokedGrantBecomesTheReconnectMessageOnEveryKindOfCall() {
        grantRevoked = true;
        String message = "Google access was revoked or expired. Reconnect Google Drive on the Sources page.";

        assertThatThrownBy(() -> client.listFiles(tenant.id(), List.of("top")))
                .isInstanceOf(SourceAccessException.class).hasMessage(message);
        assertThatThrownBy(() -> client.childFolders(tenant.id(), "root"))
                .isInstanceOf(SourceAccessException.class).hasMessage(message);
        assertThatThrownBy(() -> client.sharedWithMe(tenant.id()))
                .isInstanceOf(SourceAccessException.class).hasMessage(message);
        assertThatThrownBy(() -> client.sharedDrives(tenant.id()))
                .isInstanceOf(SourceAccessException.class).hasMessage(message);
        assertThatThrownBy(() -> client.countIndexableFiles(tenant.id(), "top", 10))
                .isInstanceOf(SourceAccessException.class).hasMessage(message);
        assertThatThrownBy(() -> client.fetchContent(tenant.id(),
                new DriveFile("f", "F", "text/plain", null, null, null, null, null)))
                .isInstanceOf(SourceAccessException.class).hasMessage(message);
        assertThat(fileQueries).isEmpty();
    }

    @Test
    void a401FromTheDriveApiBecomesTheReconnectMessage() {
        apiSays401 = true;

        assertThatThrownBy(() -> client.listFiles(tenant.id(), List.of("top")))
                .isInstanceOf(SourceAccessException.class).hasMessage(GoogleDriveClient.RECONNECT_MESSAGE);
    }

    @Test
    void reconnectingAndDisconnectingTakeEffectWithoutARestart() throws IOException {
        client.listFiles(tenant.id(), List.of("top"));
        client.childFolders(tenant.id(), "root");
        // One sign-in serves several calls.
        assertThat(refreshTokens).containsExactly("refresh-token-1");

        connection.connect(tenant.id(), "ben@example.com", "refresh-token-2");
        client.listFiles(tenant.id(), List.of("top"));
        assertThat(refreshTokens).containsExactly("refresh-token-1", "refresh-token-2");
        assertThat(authorizations).containsExactly("Bearer at-1", "Bearer at-1", "Bearer at-2");

        connection.disconnect(tenant.id());
        int callsBefore = fileQueries.size();
        assertThatThrownBy(() -> client.listFiles(tenant.id(), List.of("top")))
                .isInstanceOf(SourceAccessException.class).hasMessage(GoogleDriveClient.NOT_CONNECTED_MESSAGE);
        assertThat(fileQueries).hasSize(callsBefore);
    }

    // ---- Writes (SMA-180) ----

    private static final String ITEM_FIELDS = "id, name, mimeType, webViewLink, parents";

    @Test
    void createsAFolderSheetOrSlidesWithMetadataOnlyInAnySharedDrive() throws IOException {
        answers.put("POST /drive/v3/files", item("new1", "Plans", DriveText.FOLDER, "hr"));

        DriveItem folder = client.createFile(tenant.id(), "Plans", DriveText.FOLDER, Optional.of("hr"),
                Optional.empty());

        assertThat(folder).isEqualTo(new DriveItem("new1", "Plans", DriveText.FOLDER,
                "https://drive.example/new1", List.of("hr")));
        Call call = calls.get(0);
        assertThat(call.method()).isEqualTo("POST");
        assertThat(call.path()).isEqualTo("/drive/v3/files");
        assertThat(call.query()).containsEntry("supportsAllDrives", "true").containsEntry("fields", ITEM_FIELDS)
                .doesNotContainKey("uploadType");
        JsonObject body = json(call.body());
        assertThat(body.get("name").getAsString()).isEqualTo("Plans");
        assertThat(body.get("mimeType").getAsString()).isEqualTo(DriveText.FOLDER);
        assertThat(body.getAsJsonArray("parents").get(0).getAsString()).isEqualTo("hr");

        // No folder given: no parents sent, so Drive puts it at the top of My Drive.
        client.createFile(tenant.id(), "Budget", DriveText.GOOGLE_SHEET, Optional.empty(), Optional.empty());
        client.createFile(tenant.id(), "Deck", DriveText.GOOGLE_SLIDES, Optional.of("0ACompany"), Optional.empty());
        JsonObject sheet = json(calls.get(1).body());
        assertThat(sheet.get("mimeType").getAsString()).isEqualTo(DriveText.GOOGLE_SHEET);
        assertThat(sheet.has("parents")).isFalse();
        assertThat(json(calls.get(2).body()).get("mimeType").getAsString()).isEqualTo(DriveText.GOOGLE_SLIDES);
        assertThat(calls).allSatisfy(c -> assertThat(c.query()).containsEntry("supportsAllDrives", "true"));
    }

    @Test
    void createsADocFromMarkdownInOneMultipartUpload() throws IOException {
        answers.put("POST /upload/drive/v3/files", item("doc9", "Notes", DriveText.GOOGLE_DOC, "hr"));
        String markdown = "# Hello ünïcode\n\n- one\n- two";

        DriveItem doc = client.createFile(tenant.id(), "Notes", DriveText.GOOGLE_DOC, Optional.of("hr"),
                Optional.of(new DriveClient.DocText(DriveClient.MARKDOWN, markdown)));

        assertThat(doc.id()).isEqualTo("doc9");
        assertThat(doc.parentIds()).containsExactly("hr");
        assertThat(calls).hasSize(1);
        Call call = calls.get(0);
        assertThat(call.method()).isEqualTo("POST");
        assertThat(call.path()).isEqualTo("/upload/drive/v3/files");
        assertThat(call.query()).containsEntry("uploadType", "multipart")
                .containsEntry("supportsAllDrives", "true").containsEntry("fields", ITEM_FIELDS);
        assertThat(call.contentType()).startsWith("multipart/related");
        // The metadata part asks for a Google Doc; the media part is the markdown, which Drive converts.
        assertThat(call.body()).contains("\"mimeType\":\"" + DriveText.GOOGLE_DOC + "\"")
                .contains("\"parents\":[\"hr\"]")
                .containsPattern("(?i)content-type: text/markdown")
                .contains(markdown);

        answers.put("POST /upload/drive/v3/files", item("doc10", "Plain", DriveText.GOOGLE_DOC, "root"));
        client.createFile(tenant.id(), "Plain", DriveText.GOOGLE_DOC, Optional.empty(),
                Optional.of(new DriveClient.DocText(DriveClient.PLAIN_TEXT, "just text")));
        assertThat(calls.get(1).body()).containsPattern("(?i)content-type: text/plain").contains("just text");
    }

    @Test
    void createRefusesWhatItCannotMakeWithoutCallingDrive() {
        assertThatThrownBy(() -> client.createFile(tenant.id(), "x", "application/pdf", Optional.empty(),
                Optional.empty())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> client.createFile(tenant.id(), "x", DriveText.GOOGLE_SHEET, Optional.empty(),
                Optional.of(new DriveClient.DocText(DriveClient.PLAIN_TEXT, "a,b"))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> client.createFile(tenant.id(), "x", DriveText.GOOGLE_DOC, Optional.empty(),
                Optional.of(new DriveClient.DocText("text/html", "<b>x</b>"))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(calls).isEmpty();
    }

    @Test
    void copiesWithAnOptionalNewNameAndFolder() throws IOException {
        answers.put("POST /drive/v3/files/doc1/copy", item("copy1", "Policy v2", DriveText.GOOGLE_DOC, "ops"));

        DriveItem copy = client.copyFile(tenant.id(), "doc1", Optional.of("Policy v2"), Optional.of("ops"));

        assertThat(copy).isEqualTo(new DriveItem("copy1", "Policy v2", DriveText.GOOGLE_DOC,
                "https://drive.example/copy1", List.of("ops")));
        Call call = calls.get(0);
        assertThat(call.method()).isEqualTo("POST");
        assertThat(call.query()).containsEntry("supportsAllDrives", "true").containsEntry("fields", ITEM_FIELDS);
        JsonObject body = json(call.body());
        assertThat(body.get("name").getAsString()).isEqualTo("Policy v2");
        assertThat(body.getAsJsonArray("parents").get(0).getAsString()).isEqualTo("ops");

        // Neither given: Drive names it and keeps it in the original's folder.
        client.copyFile(tenant.id(), "doc1", Optional.empty(), Optional.empty());
        assertThat(json(calls.get(1).body()).keySet()).isEmpty();
    }

    /** A client whose writes may act as a person: tools0's key stored, example.com verified, a fake token endpoint. */
    private GoogleDriveClient delegatingClient(FakeTokenSource tokens) {
        TokenCipher cipher = new TokenCipher(DriveTestSetup.ENCRYPTION_KEY);
        GmailConnection gmail = new GmailConnection(cipher, sources, credentials, store);
        gmail.connect(tenant.id(), GmailKey.parse(TestKeys.json()).orElseThrow(), TestKeys.json());
        gmail.setDomains(tenant.id(), List.of("example.com"));
        return new GoogleDriveClient(DriveTestSetup.props(), connection, cipher, new DriveDelegation(gmail, tokens),
                "http://127.0.0.1:" + google.getAddress().getPort() + "/", URI.create(
                        "http://127.0.0.1:" + google.getAddress().getPort() + "/token"));
    }

    @Test
    void uploadsWithAResumableSessionAndCanConvertToAGoogleFormat() throws IOException {
        answers.put("PUT /upload-session", item("up1", "Proposal", DriveText.GOOGLE_DOC, "ops"));
        byte[] docx = "PK-docx-bytes".getBytes(StandardCharsets.UTF_8);

        DriveItem saved = client.uploadFile(tenant.id(), "Proposal", "application/vnd.openxmlformats-officedocument."
                + "wordprocessingml.document", docx, Optional.of(DriveText.GOOGLE_DOC), Optional.of("ops"),
                Optional.empty());

        assertThat(saved.id()).isEqualTo("up1");
        Call call = calls.get(0);
        assertThat(call.method()).isEqualTo("POST");
        assertThat(call.query()).containsEntry("uploadType", "resumable").containsEntry("supportsAllDrives", "true");
        assertThat(call.body()).contains("\"mimeType\":\"" + DriveText.GOOGLE_DOC + "\"", "\"name\":\"Proposal\"",
                "\"parents\":[\"ops\"]").doesNotContain("PK-docx-bytes");
        assertThat(sessionPuts).containsExactly("bytes 0-12/13");
        assertThat(sessionBytes.toByteArray()).isEqualTo(docx);
        assertThat(authorizations).allMatch(a -> a != null && a.startsWith("Bearer "));

        // No conversion: the metadata names no Google type.
        client.uploadFile(tenant.id(), "a.pdf", "application/pdf", docx, Optional.empty(), Optional.empty(),
                Optional.empty());
        assertThat(calls.get(1).body()).doesNotContain("vnd.google-apps");
        assertThatThrownBy(() -> client.uploadFile(tenant.id(), "x", "text/plain", docx,
                Optional.of(DriveText.FOLDER), Optional.empty(), Optional.empty()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aLargeUploadGoesUpInChunksOfOneSessionAndArrivesWhole() throws IOException {
        answers.put("PUT /upload-session", item("big1", "big.bin", "application/octet-stream", "ops"));
        byte[] big = new byte[12 * 1024 * 1024 + 123]; // over 5 MB and over one 10 MB chunk
        new java.util.Random(7).nextBytes(big);

        DriveItem saved = client.uploadFile(tenant.id(), "big.bin", "application/octet-stream", big, Optional.empty(),
                Optional.of("ops"), Optional.empty());

        assertThat(saved.id()).isEqualTo("big1");
        assertThat(calls).hasSize(1); // one session
        assertThat(sessionPuts.size()).isGreaterThanOrEqualTo(2);
        assertThat(sessionPuts.get(sessionPuts.size() - 1)).endsWith("/" + big.length);
        assertThat(sessionBytes.toByteArray()).isEqualTo(big);
    }

    @Test
    void aDelegatedWriteSendsTheDelegatedTokenAndNeverTouchesTheStoredRefreshToken() throws IOException {
        FakeTokenSource tokens = new FakeTokenSource();
        GoogleDriveClient asUser = delegatingClient(tokens);
        answers.put("POST /drive/v3/files/doc1/copy", item("copy1", "Policy v2", DriveText.GOOGLE_DOC, "ops"));
        authorizations.clear();

        asUser.copyFile(tenant.id(), "doc1", Optional.empty(), Optional.empty(), Optional.of("ina@example.com"));
        asUser.copyFile(tenant.id(), "doc1", Optional.empty(), Optional.empty(), Optional.of("ina@example.com"));

        assertThat(tokens.requests).containsExactly("ina@example.com|" + HttpGmailClient.DRIVE_SCOPE); // cached
        assertThat(refreshTokens).isEmpty();
        assertThat(calls).hasSize(2);
    }

    @Test
    void whenGoogleRefusesTheDelegatedTokenTheAdminIsToldWhichScopeToAdd() {
        FakeTokenSource tokens = new FakeTokenSource();
        tokens.unauthorisedScopes.add(HttpGmailClient.DRIVE_SCOPE);
        GoogleDriveClient asUser = delegatingClient(tokens);

        assertThatThrownBy(() -> asUser.createFile(tenant.id(), "X", DriveText.FOLDER, Optional.empty(),
                Optional.empty(), Optional.of("ina@example.com")))
                .isInstanceOf(SourceAccessException.class)
                .hasMessageContaining("https://www.googleapis.com/auth/drive");
        assertThat(calls).isEmpty();
    }

    @Test
    void aDelegatedWriteSaysYouNotTheConnectedAccountWhenDriveRefuses() {
        FakeTokenSource tokens = new FakeTokenSource();
        GoogleDriveClient asUser = delegatingClient(tokens);
        statuses.put("POST /drive/v3/files/doc1/copy", 404);

        assertThatThrownBy(() -> asUser.copyFile(tenant.id(), "doc1", Optional.empty(), Optional.empty(),
                Optional.of("ina@example.com")))
                .hasMessage(GoogleDriveClient.NOT_FOUND_AS_USER_MESSAGE);
        statuses.put("POST /drive/v3/files/doc1/copy", 401);
        assertThatThrownBy(() -> asUser.copyFile(tenant.id(), "doc1", Optional.empty(), Optional.empty(),
                Optional.of("ina@example.com")))
                .hasMessage(GoogleDriveClient.DELEGATION_DENIED_MESSAGE);
    }

    @Test
    void movesOutOfEveryCurrentFolderIntoTheNewOne() throws IOException {
        answers.put("GET /drive/v3/files/f1", item("f1", "Notes", DriveText.GOOGLE_DOC, "a", "b"));
        answers.put("PATCH /drive/v3/files/f1", item("f1", "Notes", DriveText.GOOGLE_DOC, "c"));

        DriveItem moved = client.moveFile(tenant.id(), "f1", "c");

        assertThat(moved.id()).isEqualTo("f1");
        assertThat(moved.name()).isEqualTo("Notes");
        assertThat(moved.parentIds()).containsExactly("c");
        assertThat(calls).extracting(Call::method).containsExactly("GET", "PATCH");
        assertThat(calls.get(0).query()).containsEntry("supportsAllDrives", "true");
        Call update = calls.get(1);
        assertThat(update.path()).isEqualTo("/drive/v3/files/f1");
        assertThat(update.query()).containsEntry("supportsAllDrives", "true")
                .containsEntry("addParents", "c")
                .containsEntry("removeParents", "a,b")
                .containsEntry("fields", ITEM_FIELDS);
        assertThat(json(update.body()).keySet()).isEmpty();
    }

    @Test
    void movingIntoTheOnlyCurrentFolderSendsNoUpdate() throws IOException {
        answers.put("GET /drive/v3/files/f1", item("f1", "Notes", DriveText.GOOGLE_DOC, "c"));

        DriveItem moved = client.moveFile(tenant.id(), "f1", "c");

        assertThat(moved.parentIds()).containsExactly("c");
        assertThat(calls).extracting(Call::method).containsExactly("GET");
    }

    @Test
    void movingToRootComparesWithMyDrivesRealId() throws IOException {
        answers.put("GET /drive/v3/files/f1", item("f1", "Notes", DriveText.GOOGLE_DOC, "0AMyDrive"));
        answers.put("GET /drive/v3/files/root", "{\"id\": \"0AMyDrive\"}");

        client.moveFile(tenant.id(), "f1", DriveClient.MY_DRIVE);

        // Already at the top of My Drive: the parent is not removed and re-added.
        assertThat(calls).extracting(Call::path).containsExactly("/drive/v3/files/f1", "/drive/v3/files/root");

        answers.put("GET /drive/v3/files/f2", item("f2", "Other", DriveText.GOOGLE_DOC, "hr"));
        answers.put("PATCH /drive/v3/files/f2", item("f2", "Other", DriveText.GOOGLE_DOC, "0AMyDrive"));
        client.moveFile(tenant.id(), "f2", DriveClient.MY_DRIVE);
        assertThat(calls.get(calls.size() - 1).query()).containsEntry("addParents", "0AMyDrive")
                .containsEntry("removeParents", "hr");
    }

    @Test
    void anInsufficientScope403MeansTheGrantIsReadOnly() {
        String scope403 = """
                {"error": {"code": 403, "message": "Request had insufficient authentication scopes.",
                  "errors": [{"message": "Insufficient Permission", "domain": "global",
                              "reason": "insufficientPermissions"}],
                  "status": "PERMISSION_DENIED",
                  "details": [{"@type": "type.googleapis.com/google.rpc.ErrorInfo",
                               "reason": "ACCESS_TOKEN_SCOPE_INSUFFICIENT"}]}}
                """;
        refuse("POST /drive/v3/files", 403, scope403);
        refuse("POST /upload/drive/v3/files", 403, scope403);
        refuse("POST /drive/v3/files/doc1/copy", 403, scope403);
        answers.put("GET /drive/v3/files/f1", item("f1", "Notes", DriveText.GOOGLE_DOC, "a"));
        refuse("PATCH /drive/v3/files/f1", 403, scope403);

        assertThatThrownBy(() -> client.createFile(tenant.id(), "x", DriveText.FOLDER, Optional.empty(),
                Optional.empty()))
                .isInstanceOf(SourceAccessException.class).hasMessage(GoogleDriveClient.WRITE_SCOPE_MESSAGE);
        assertThatThrownBy(() -> client.createFile(tenant.id(), "x", DriveText.GOOGLE_DOC, Optional.empty(),
                Optional.of(new DriveClient.DocText(DriveClient.PLAIN_TEXT, "t"))))
                .isInstanceOf(SourceAccessException.class).hasMessage(GoogleDriveClient.WRITE_SCOPE_MESSAGE);
        assertThatThrownBy(() -> client.copyFile(tenant.id(), "doc1", Optional.empty(), Optional.empty()))
                .isInstanceOf(SourceAccessException.class).hasMessage(GoogleDriveClient.WRITE_SCOPE_MESSAGE);
        assertThatThrownBy(() -> client.moveFile(tenant.id(), "f1", "c"))
                .isInstanceOf(SourceAccessException.class).hasMessage(GoogleDriveClient.WRITE_SCOPE_MESSAGE);
        assertThat(GoogleDriveClient.WRITE_SCOPE_MESSAGE).isEqualTo("Google Drive is connected read-only. "
                + "An admin must reconnect Google on the Sources page to enable Drive writes.");

        // Only the newer details-style reason is enough too.
        refuse("POST /drive/v3/files/doc1/copy", 403, """
                {"error": {"code": 403, "status": "PERMISSION_DENIED",
                  "details": [{"reason": "ACCESS_TOKEN_SCOPE_INSUFFICIENT"}]}}""");
        assertThatThrownBy(() -> client.copyFile(tenant.id(), "doc1", Optional.empty(), Optional.empty()))
                .isInstanceOf(SourceAccessException.class).hasMessage(GoogleDriveClient.WRITE_SCOPE_MESSAGE);
    }

    @Test
    void aFileThatCannotBeChangedOrSeenGetsAPlainMessage() {
        refuse("POST /drive/v3/files/doc1/copy", 403, """
                {"error": {"code": 403, "message": "The user does not have sufficient permissions for file doc1.",
                  "errors": [{"reason": "insufficientFilePermissions", "message": "secret detail"}]}}""");
        refuse("GET /drive/v3/files/gone", 404, """
                {"error": {"code": 404, "message": "File not found: gone.",
                  "errors": [{"reason": "notFound", "locationType": "parameter", "location": "fileId"}]}}""");

        assertThatThrownBy(() -> client.copyFile(tenant.id(), "doc1", Optional.empty(), Optional.empty()))
                .isExactlyInstanceOf(IOException.class)
                .hasMessage("The connected Google account is not allowed to change that file or folder.");
        assertThatThrownBy(() -> client.moveFile(tenant.id(), "gone", "c"))
                .isExactlyInstanceOf(IOException.class)
                .hasMessage("Google Drive has no file or folder with that id, or the connected account cannot see it.");
        assertThat(calls).extracting(Call::method).containsExactly("POST", "GET");
    }

    @Test
    void anyOtherRefusalPassesOnOnlyGooglesReasonCode() {
        refuse("POST /drive/v3/files/folder1/copy", 403, """
                {"error": {"code": 403, "message": "This file cannot be copied by the user. http://x/?token=abc",
                  "errors": [{"reason": "fileNotCopyable", "message": "This file cannot be copied."}]}}""");
        refuse("POST /drive/v3/files", 400, """
                {"error": {"code": 400, "message": "Bad", "errors": [{"reason": "bad Request<script>"}]}}""");
        refuse("POST /drive/v3/files/doc2/copy", 500, "upstream exploded at http://internal/");

        assertThatThrownBy(() -> client.copyFile(tenant.id(), "folder1", Optional.empty(), Optional.empty()))
                .isExactlyInstanceOf(IOException.class)
                .hasMessage("Google Drive did not accept the request: fileNotCopyable");
        assertThatThrownBy(() -> client.createFile(tenant.id(), "x", DriveText.FOLDER, Optional.empty(),
                Optional.empty()))
                .hasMessage("Google Drive did not accept the request: badRequestscript");
        assertThatThrownBy(() -> client.copyFile(tenant.id(), "doc2", Optional.empty(), Optional.empty()))
                .hasMessage("Google Drive did not accept the request: HTTP 500");
    }

    @Test
    void aRevokedOrMissingGrantStopsEveryWriteBeforeDriveIsCalled() throws IOException {
        grantRevoked = true;
        assertThatThrownBy(() -> client.createFile(tenant.id(), "x", DriveText.FOLDER, Optional.empty(),
                Optional.empty()))
                .isInstanceOf(SourceAccessException.class).hasMessage(GoogleDriveClient.RECONNECT_MESSAGE);
        assertThatThrownBy(() -> client.copyFile(tenant.id(), "doc1", Optional.empty(), Optional.empty()))
                .isInstanceOf(SourceAccessException.class).hasMessage(GoogleDriveClient.RECONNECT_MESSAGE);
        assertThatThrownBy(() -> client.moveFile(tenant.id(), "f1", "c"))
                .isInstanceOf(SourceAccessException.class).hasMessage(GoogleDriveClient.RECONNECT_MESSAGE);
        assertThat(calls).isEmpty();

        grantRevoked = false;
        apiSays401 = true;
        assertThatThrownBy(() -> client.copyFile(tenant.id(), "doc1", Optional.empty(), Optional.empty()))
                .isInstanceOf(SourceAccessException.class).hasMessage(GoogleDriveClient.RECONNECT_MESSAGE);

        connection.disconnect(tenant.id());
        assertThatThrownBy(() -> client.moveFile(tenant.id(), "f1", "c"))
                .isInstanceOf(SourceAccessException.class).hasMessage(GoogleDriveClient.NOT_CONNECTED_MESSAGE);
    }

    /** A Drive file resource as a write returns it. */
    // ---- SMA-191: reads and comments as the person asking ----

    private static final String ASKER = "ina@example.com";

    @Test
    void describesReadsAndExportsAFileAsThePersonWithTheDelegatedToken() throws IOException {
        FakeTokenSource tokens = new FakeTokenSource();
        GoogleDriveClient asUser = delegatingClient(tokens);
        answers.put("GET /drive/v3/files/doc1", """
                {"id": "doc1", "name": "Pricing", "mimeType": "application/vnd.google-apps.document",
                 "modifiedTime": "2026-12-01T09:00:00.000Z", "webViewLink": "https://docs.google.com/document/d/doc1/edit",
                 "owners": [{"displayName": "Ina", "emailAddress": "ina@example.com"}]}""");
        answers.put("GET /download/drive/v3/files/doc1/export", "Plans and prices");
        answers.put("GET /download/drive/v3/files/pdf1", "%PDF-bytes");
        authorizations.clear();

        DriveFile file = asUser.describe(tenant.id(), "doc1", ASKER);
        byte[] text = asUser.read(tenant.id(), "doc1", Optional.of("text/plain"), 1000, ASKER);
        byte[] pdf = asUser.read(tenant.id(), "pdf1", Optional.empty(), 1000, ASKER);

        assertThat(file.name()).isEqualTo("Pricing");
        assertThat(file.ownerEmail()).isEqualTo("ina@example.com");
        assertThat(file.modifiedTime()).isEqualTo(java.time.Instant.parse("2026-12-01T09:00:00Z"));
        assertThat(calls.get(0).query()).containsEntry("supportsAllDrives", "true");
        assertThat(calls.get(0).query().get("fields")).contains("owners(displayName, emailAddress)", "modifiedTime");
        assertThat(new String(text, StandardCharsets.UTF_8)).isEqualTo("Plans and prices");
        assertThat(calls.get(1).query()).containsEntry("mimeType", "text/plain");
        assertThat(new String(pdf, StandardCharsets.UTF_8)).isEqualTo("%PDF-bytes");
        assertThat(calls.get(2).query()).containsEntry("alt", "media");
        assertThat(tokens.requests).containsExactly(ASKER + "|" + HttpGmailClient.DRIVE_SCOPE);
        assertThat(authorizations).allMatch(a -> a.equals("Bearer tok-" + ASKER + "-1"));
        assertThat(refreshTokens).isEmpty();

        // More bytes than asked for: too large, whatever Drive sent.
        assertThatThrownBy(() -> asUser.read(tenant.id(), "pdf1", Optional.empty(), 5, ASKER))
                .isInstanceOf(DriveReadException.class)
                .satisfies(e -> assertThat(((DriveReadException) e).code()).isEqualTo(DriveReadException.TOO_LARGE));
    }

    @Test
    void listsAFoldersDirectChildrenWithANameFilterCountingAllMatches() throws IOException {
        GoogleDriveClient asUser = delegatingClient(new FakeTokenSource());
        String q = "'f1' in parents and trashed = false and name contains 'Ana\\'s'";
        fileAnswers.put(q, """
                {"nextPageToken": "p2", "files": [
                  {"id": "a", "name": "Ana's plan", "mimeType": "application/vnd.google-apps.document",
                   "webViewLink": "https://docs.google.com/document/d/a/edit",
                   "owners": [{"emailAddress": "ana@example.com"}]},
                  {"id": "b", "name": "Ana's sheet", "mimeType": "application/vnd.google-apps.spreadsheet"}]}""");
        fileAnswers.put(q + "|p2", """
                {"files": [{"id": "c", "name": "Ana's notes.pdf", "mimeType": "application/pdf"}]}""");

        DriveClient.Children children = asUser.listChildren(tenant.id(), "f1", Optional.of("Ana's"), 2, ASKER);

        assertThat(children.files()).extracting(DriveFile::id).containsExactly("a", "b");
        assertThat(children.files().get(0).ownerEmail()).isEqualTo("ana@example.com");
        assertThat(children.total()).isEqualTo(3);
        assertThat(children.truncated()).isTrue();
        assertThat(fileQueries.get(0)).containsEntry("orderBy", "folder,name").containsEntry("supportsAllDrives", "true")
                .containsEntry("includeItemsFromAllDrives", "true");

        DriveClient.Children all = asUser.listChildren(tenant.id(), "f1", Optional.of("Ana's"), 50, ASKER);
        assertThat(all.total()).isEqualTo(3);
        assertThat(all.truncated()).isFalse();
    }

    @Test
    void addsACommentWithAQuoteAsThePerson() throws IOException {
        GoogleDriveClient asUser = delegatingClient(new FakeTokenSource());
        answers.put("POST /drive/v3/files/doc1/comments", "{\"id\": \"AAAAc1\"}");

        String id = asUser.addComment(tenant.id(), "doc1", "Q3 numbers are out of date", Optional.of("Q3 revenue"),
                ASKER);

        assertThat(id).isEqualTo("AAAAc1");
        Call call = calls.get(0);
        assertThat(call.query()).containsEntry("fields", "id");
        JsonObject body = json(call.body());
        assertThat(body.get("content").getAsString()).isEqualTo("Q3 numbers are out of date");
        assertThat(body.getAsJsonObject("quotedFileContent").get("value").getAsString()).isEqualTo("Q3 revenue");
        assertThat(body.getAsJsonObject("quotedFileContent").get("mimeType").getAsString()).isEqualTo("text/plain");

        asUser.addComment(tenant.id(), "doc1", "No quote", Optional.empty(), ASKER);
        assertThat(json(calls.get(1).body()).has("quotedFileContent")).isFalse();
    }

    @Test
    void readRefusalsBecomeCodesThePersonCanActOn() {
        GoogleDriveClient asUser = delegatingClient(new FakeTokenSource());
        refuse("GET /drive/v3/files/gone", 404, """
                {"error": {"code": 404, "errors": [{"reason": "notFound"}]}}""");
        refuse("GET /download/drive/v3/files/big/export", 403, """
                {"error": {"code": 403, "errors": [{"reason": "exportSizeLimitExceeded"}]}}""");
        refuse("GET /download/drive/v3/files/bin/export", 403, """
                {"error": {"code": 403, "errors": [{"reason": "fileNotExportable"}]}}""");
        refuse("POST /drive/v3/files/doc1/comments", 403, """
                {"error": {"code": 403, "errors": [{"reason": "insufficientFilePermissions"}]}}""");
        refuse("GET /drive/v3/files/denied", 401, "{\"error\": {\"code\": 401}}");
        refuse("GET /drive/v3/files/odd", 400, """
                {"error": {"code": 400, "errors": [{"reason": "invalidParameter"}]}}""");

        assertThat(code(() -> asUser.describe(tenant.id(), "gone", ASKER))).isEqualTo(DriveReadException.NOT_FOUND);
        assertThat(code(() -> asUser.read(tenant.id(), "big", Optional.of("text/plain"), 1000, ASKER)))
                .isEqualTo(DriveReadException.TOO_LARGE);
        assertThat(code(() -> asUser.read(tenant.id(), "bin", Optional.of("text/plain"), 1000, ASKER)))
                .isEqualTo(DriveReadException.UNSUPPORTED);
        assertThatThrownBy(() -> asUser.addComment(tenant.id(), "doc1", "x", Optional.empty(), ASKER))
                .isInstanceOf(DriveReadException.class).hasMessage(GoogleDriveClient.COMMENT_NO_ACCESS_MESSAGE);
        assertThatThrownBy(() -> asUser.describe(tenant.id(), "denied", ASKER))
                .isInstanceOf(SourceAccessException.class).hasMessage(GoogleDriveClient.DELEGATION_DENIED_MESSAGE);
        assertThatThrownBy(() -> asUser.describe(tenant.id(), "odd", ASKER))
                .isExactlyInstanceOf(IOException.class)
                .hasMessage(GoogleDriveClient.NOT_ACCEPTED_PREFIX + "invalidParameter");
    }

    private interface Throwing {
        void run() throws IOException;
    }

    private static String code(Throwing call) {
        try {
            call.run();
        } catch (DriveReadException e) {
            return e.code();
        } catch (IOException e) {
            return "other: " + e;
        }
        return "none";
    }

    private static String item(String id, String name, String mimeType, String... parents) {
        JsonObject f = new JsonObject();
        f.addProperty("id", id);
        f.addProperty("name", name);
        f.addProperty("mimeType", mimeType);
        f.addProperty("webViewLink", "https://drive.example/" + id);
        com.google.gson.JsonArray p = new com.google.gson.JsonArray();
        for (String parent : parents) {
            p.add(parent);
        }
        f.add("parents", p);
        return f.toString();
    }

    private void refuse(String key, int status, String body) {
        statuses.put(key, status);
        answers.put(key, body);
    }

    /** Records a non-list call and answers it from {@link #answers}. */
    private void answer(HttpExchange exchange, Map<String, String> query) throws IOException {
        String override = exchange.getRequestHeaders().getFirst("X-HTTP-Method-Override");
        String method = override != null ? override : exchange.getRequestMethod();
        String path = exchange.getRequestURI().getPath();
        byte[] raw = exchange.getRequestBody().readAllBytes();
        if ("gzip".equals(exchange.getRequestHeaders().getFirst("Content-Encoding"))) {
            raw = new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(raw)).readAllBytes();
        }
        String body = new String(raw, StandardCharsets.UTF_8);
        calls.add(new Call(method, path, query, exchange.getRequestHeaders().getFirst("Content-Type"), body));
        String key = method + " " + path;
        respond(exchange, statuses.getOrDefault(key, 200), answers.getOrDefault(key, "{}"));
    }

    private static JsonObject json(String body) {
        return JsonParser.parseString(body).getAsJsonObject();
    }

    private static void respond(HttpExchange exchange, int status, String json) throws IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json; charset=UTF-8");
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    private static Map<String, String> form(String encoded) {
        Map<String, String> params = new LinkedHashMap<>();
        if (encoded == null || encoded.isEmpty()) {
            return params;
        }
        for (String pair : encoded.split("&")) {
            int eq = pair.indexOf('=');
            params.put(URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
                    URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
        }
        return params;
    }
}
