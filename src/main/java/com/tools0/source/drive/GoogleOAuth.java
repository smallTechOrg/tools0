package com.tools0.source.drive;

import java.io.IOException;

/** The network edge to Google's OAuth endpoints. Tests substitute a fake. */
public interface GoogleOAuth {

    /** Full Drive access: read, and the create, copy and move tools (C13). The scope tools0 asks for. */
    String DRIVE_SCOPE = "https://www.googleapis.com/auth/drive";
    /** What tenants connected before SMA-180 granted: reading only. */
    String DRIVE_READONLY_SCOPE = "https://www.googleapis.com/auth/drive.readonly";

    /**
     * What Google returned for an authorization code.
     *
     * @param refreshToken null when Google did not issue one
     * @param accountEmail the signed-in account, null when Google did not say
     * @param scope        the space-separated scopes actually granted
     */
    record Grant(String refreshToken, String accountEmail, String scope) {

        /** True for {@code drive} or {@code drive.readonly}. */
        public boolean canReadDrive() {
            return has(DRIVE_SCOPE) || has(DRIVE_READONLY_SCOPE);
        }

        /** True only for {@code drive}. */
        public boolean canWriteDrive() {
            return has(DRIVE_SCOPE);
        }

        private boolean has(String wanted) {
            return scope != null && (" " + scope + " ").contains(" " + wanted + " ");
        }

        /** Never prints the token. */
        @Override
        public String toString() {
            return "Grant[accountEmail=" + accountEmail + ", scope=" + scope + "]";
        }
    }

    /** The Google page the admin is sent to. {@code state} comes back unchanged on the callback. */
    String authorizationUrl(String state);

    /** Exchanges the code from the callback for a grant. */
    Grant exchange(String code) throws IOException;
}
