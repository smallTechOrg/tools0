package com.tools0.source.drive;

import java.util.List;

/** A file or folder as Drive returned it after a write. parentIds may be empty, never null. */
public record DriveItem(String id, String name, String mimeType, String webViewLink, List<String> parentIds) {

    public DriveItem {
        parentIds = parentIds == null ? List.of() : List.copyOf(parentIds);
    }
}
