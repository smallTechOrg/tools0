package com.tools0.source.gmail;

import java.io.IOException;

/**
 * Signs a service account's JWT without a downloadable key (the org policy forbids creating keys): Google signs it
 * for us. A seam for tests.
 */
public interface JwtSigner {

    /**
     * The signed JWT for {@code claimsJson} (a JSON object of claims: iss, sub, scope, aud, iat, exp) signed as
     * {@code serviceAccount}. Throws {@link OperatorSetupException} when tools0's own runtime may not sign as it.
     */
    String sign(String serviceAccount, String claimsJson) throws IOException;
}
