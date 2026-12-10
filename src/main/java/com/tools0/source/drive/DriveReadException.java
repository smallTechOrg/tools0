package com.tools0.source.drive;

import java.io.IOException;

/**
 * Drive refused to show a file to the person asking, for a reason they can act on. {@link #code()} is one of
 * {@link #NO_ACCESS}, {@link #NOT_FOUND}, {@link #UNSUPPORTED} or {@link #TOO_LARGE}; the message is a plain sentence
 * of tools0's own (never Google's raw text).
 */
public class DriveReadException extends IOException {

    public static final String NO_ACCESS = "no_access";
    public static final String NOT_FOUND = "not_found";
    public static final String UNSUPPORTED = "unsupported";
    public static final String TOO_LARGE = "too_large";

    private final String code;

    public DriveReadException(String code, String message) {
        super(message);
        this.code = code;
    }

    public String code() {
        return code;
    }
}
