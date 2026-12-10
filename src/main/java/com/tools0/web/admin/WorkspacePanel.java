package com.tools0.web.admin;

import com.tools0.source.drive.DriveDelegation;
import com.tools0.source.gmail.GmailConnection;
import com.tools0.source.gmail.GmailKey;
import com.tools0.source.gmail.WorkspaceAccess;
import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Component;
import org.springframework.ui.Model;

/**
 * What the Sources page shows for Google Workspace access (SMA-185): which service account acts (tools0's or the
 * tenant's own), its client ID and the exact scope list to authorise, the verified domains and whether Drive writes
 * act as the person asking. Reads only the database; never shows a key.
 */
@Component
public class WorkspacePanel {

    public static final String ID = "workspace";

    /** {@code state}: ready (a service account is available) or unavailable (none configured, none pasted). */
    public record Panel(String state, boolean ownKey, String serviceAccount, String clientId, String scopes,
                        List<String> scopeList, String adminEmail, List<String> domains, boolean driveActive) {}

    private final GmailConnection connection;
    private final DriveDelegation delegation;

    public WorkspacePanel(GmailConnection connection, DriveDelegation delegation) {
        this.connection = connection;
        this.delegation = delegation;
    }

    public void addTo(Model model, long tenantId) {
        Optional<GmailKey> account = connection.effectiveAccount(tenantId);
        String state = account.isPresent() ? "ready" : "unavailable";
        model.addAttribute("workspace", new Panel(state, connection.usesOwnKey(tenantId),
                account.map(GmailKey::email).orElse(null), account.map(GmailKey::clientId).orElse(null),
                String.join(",", WorkspaceAccess.SCOPES), WorkspaceAccess.SCOPES,
                connection.adminEmail(tenantId).orElse(null), connection.domains(tenantId),
                delegation.active(tenantId)));
        model.addAttribute("driveDelegationActive", delegation.active(tenantId));
    }
}
