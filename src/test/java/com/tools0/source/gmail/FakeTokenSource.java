package com.tools0.source.gmail;

import com.tools0.source.SourceAccessException;
import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CopyOnWriteArraySet;

/**
 * A stand-in for Google's token endpoint: hands out a token for (subject, scope) unless that scope has not been
 * "authorised" in the fake Admin console. Records every request as {@code subject|scope}.
 */
public class FakeTokenSource implements TokenSource {

    public final List<String> requests = new CopyOnWriteArrayList<>();
    /** Scopes the admin did not authorise: asking for one fails like Google's unauthorized_client. */
    public final Set<String> unauthorisedScopes = new CopyOnWriteArraySet<>();
    /** Subjects that do not exist in Workspace. */
    public final Set<String> unknownSubjects = new CopyOnWriteArraySet<>();
    /** tools0's own service account cannot be used (an operator setup problem). */
    public volatile boolean operatorProblem;
    public volatile Instant expiresAt = Instant.now().plusSeconds(3600);

    public void reset() {
        requests.clear();
        unauthorisedScopes.clear();
        unknownSubjects.clear();
        operatorProblem = false;
        expiresAt = Instant.now().plusSeconds(3600);
    }

    @Override
    public Token token(String keyJson, String subject, String scope) throws IOException {
        requests.add(subject + "|" + scope);
        if (operatorProblem) {
            throw new OperatorSetupException(OperatorSetupException.cannotSign("tools0@x.iam.gserviceaccount.com"));
        }
        if (unknownSubjects.contains(subject)) {
            throw new SourceAccessException(HttpGmailClient.cannotImpersonate(subject));
        }
        if (unauthorisedScopes.contains(scope)) {
            throw new SourceAccessException(HttpGmailClient.DRIVE_SCOPE.equals(scope)
                    ? GoogleTokenSource.driveDelegation(subject) : HttpGmailClient.delegation(subject));
        }
        return new Token("tok-" + subject + "-" + requests.size(), expiresAt);
    }
}
