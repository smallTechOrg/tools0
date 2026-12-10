package com.tools0.web.admin;

import com.tools0.source.SourceAccessException;
import com.tools0.source.gmail.WorkspaceAccess;
import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
import org.springframework.web.servlet.view.RedirectView;

/** The "Check access" button of the Google Workspace access section of the Sources page (SMA-185). */
@Controller
public class WorkspaceController {

    private static final Logger log = LoggerFactory.getLogger(WorkspaceController.class);
    private static final String BASE = SourcesController.PAGE + "/workspace";

    private final WorkspaceAccess access;

    public WorkspaceController(WorkspaceAccess access) {
        this.access = access;
    }

    @PostMapping(BASE + "/check")
    public RedirectView check(AdminPrincipal admin, @RequestParam(name = "adminEmail", required = false) String adminEmail,
                              RedirectAttributes flash) {
        try {
            WorkspaceAccess.Result result = access.check(admin.tenantId(), adminEmail, admin.email());
            flash.addFlashAttribute("workspaceCheck", result);
            flash.addFlashAttribute(result.verified() ? "notice" : "error", result.verified()
                    ? "Access checked for " + result.adminEmail() + ". tools0 may now act as people on "
                            + String.join(", ", result.domains()) + "."
                    : "Google did not accept tools0's service account for " + result.adminEmail()
                            + ". Authorise it in the Admin console (steps above), then check again.");
        } catch (WorkspaceAccess.Refused e) {
            flash.addFlashAttribute("error", e.getMessage());
        } catch (SourceAccessException e) {
            flash.addFlashAttribute("error", e.getMessage());
        } catch (IOException | RuntimeException e) {
            log.warn("Workspace access check failed: {}", e.getClass().getSimpleName());
            flash.addFlashAttribute("error", "Could not reach Google. Try again in a moment.");
        }
        RedirectView view = new RedirectView(SourcesController.PAGE + "#" + WorkspacePanel.ID, true);
        view.setExpandUriTemplateVariables(false);
        view.setExposeModelAttributes(false);
        return view;
    }
}
