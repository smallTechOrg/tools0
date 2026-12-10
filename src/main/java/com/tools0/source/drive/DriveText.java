package com.tools0.source.drive;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;

/** Which Drive file types are indexed and how their content becomes plain text. */
public final class DriveText {

    public static final String FOLDER = "application/vnd.google-apps.folder";
    public static final String GOOGLE_DOC = "application/vnd.google-apps.document";
    public static final String GOOGLE_SHEET = "application/vnd.google-apps.spreadsheet";
    public static final String GOOGLE_SLIDES = "application/vnd.google-apps.presentation";
    public static final String PDF = "application/pdf";
    public static final String HTML = "text/html";

    /** Files larger than this are skipped. */
    public static final long MAX_BYTES = 20L * 1024 * 1024;

    /**
     * Google-native type -> the format it is exported in. A CSV export of a spreadsheet
     * contains only its first sheet; acceptable for now.
     */
    private static final Map<String, String> EXPORTS = Map.of(
            GOOGLE_DOC, "text/plain",
            GOOGLE_SHEET, "text/csv",
            GOOGLE_SLIDES, "text/plain");

    private static final Set<String> PLAIN_TEXT = Set.of("text/plain", "text/markdown", "text/csv", "text/vtt",
            "application/json");

    private DriveText() {}

    public static boolean supported(String mimeType) {
        return mimeType != null && (EXPORTS.containsKey(mimeType) || PDF.equals(mimeType)
                || PLAIN_TEXT.contains(mimeType) || HTML.equals(mimeType) || OfficeText.supported(mimeType));
    }

    /** True for a file tools0 indexes: a supported type that is not over the size limit. */
    public static boolean indexable(String mimeType, Long size) {
        return supported(mimeType) && (size == null || size <= MAX_BYTES);
    }

    /** The export format for a Google-native type; empty for files that are downloaded as stored. */
    public static Optional<String> exportMimeType(String mimeType) {
        return Optional.ofNullable(EXPORTS.get(mimeType));
    }

    /** Media type of an Excel workbook; a Google Sheet exported this way keeps every tab. */
    public static final String XLSX = OfficeText.XLSX;

    /** A workbook (an exported Google Sheet or an .xlsx) as text: each tab as "Tab: <name>", then its rows. */
    public static String sheetTabs(byte[] xlsx) throws IOException {
        return OfficeText.sheetTabs(xlsx);
    }

    /** Plain text of a supported file, given the bytes {@link DriveClient#fetchContent} returned. */
    public static String extract(String mimeType, byte[] content) throws IOException {
        if (!supported(mimeType)) {
            throw new IllegalArgumentException("Unsupported type: " + mimeType);
        }
        if (PDF.equals(mimeType)) {
            try (PDDocument pdf = Loader.loadPDF(content)) {
                return new PDFTextStripper().getText(pdf);
            }
        }
        if (HTML.equals(mimeType)) {
            return new String(content, StandardCharsets.UTF_8)
                    .replaceAll("(?is)<(script|style)[^>]*>.*?</\\1>", " ")
                    .replaceAll("(?s)<[^>]+>", " ")
                    .replace("&nbsp;", " ").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
                    .replaceAll("[ \\t]+", " ").replaceAll("\\s*\\n\\s*", "\n").strip();
        }
        if (OfficeText.supported(mimeType)) {
            return OfficeText.extract(mimeType, content);
        }
        String text = new String(content, StandardCharsets.UTF_8);
        // Drive's text exports start with a byte order mark.
        return text.startsWith("﻿") ? text.substring(1) : text;
    }
}
