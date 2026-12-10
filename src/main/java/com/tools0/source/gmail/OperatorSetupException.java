package com.tools0.source.gmail;

import com.tools0.source.SourceAccessException;

/**
 * tools0's own keyless service account cannot be used: a deployment problem for the operator (a missing role, a
 * disabled API, no runtime credentials), never something a tenant can fix. Its message says so.
 */
public class OperatorSetupException extends SourceAccessException {

    public OperatorSetupException(String message) {
        super(message);
    }

    /** The message for a service account that tools0's runtime may not sign as. */
    public static String cannotSign(String serviceAccount) {
        return "tools0's Google Workspace service account (" + serviceAccount + ") can't be used right now. This is a "
                + "tools0 server setting, not something your company can change: the tools0 operator must give "
                + "tools0's runtime service account the Service Account Token Creator role on it and enable the IAM "
                + "Credentials API.";
    }
}
