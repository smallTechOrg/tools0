package com.tools0.web;

import com.tools0.config.Tools0Properties;
import com.tools0.tenant.local.LocalTenantResolver;
import com.tools0.web.StatusContributor.ComponentStatus;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ResponseBody;

@Controller
public class StatusController {

    private final StatusService status;
    private final LocalTenantResolver local;
    private final Tools0Properties props;
    private final JdbcClient jdbc;
    private final String version;

    /**
     * The public status page and /health report the configured local tenant only, never any other tenant. In
     * multi-tenant mode there is no single tenant to show: / is the landing page and /health says only status and
     * version.
     */
    public StatusController(StatusService status, LocalTenantResolver local, Tools0Properties props, JdbcClient jdbc,
            @Value("${TOOLS0_VERSION:dev}") String version) {
        this.status = status;
        this.local = local;
        this.props = props;
        this.jdbc = jdbc;
        this.version = version == null || version.isBlank() ? "dev" : version.strip();
    }

    @GetMapping("/")
    public String page(Model model) {
        if (props.multiTenant()) {
            return "landing";
        }
        model.addAttribute("s", status.snapshot(local.tenant().id()));
        return "status";
    }

    /**
     * The agent standard's health check (zer0 spec/agent-standard.md section 4): {@code {"status":"ok","version":...}}
     * when the database answers, else {@code "error"} with HTTP 503. Public and cheap enough for the Cloud Run startup
     * probe. Hosted, the endpoint is open to the world, so it says only that; on a developer machine it also shows the
     * local tenant's integrations underneath.
     */
    @GetMapping("/health")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> health() {
        Map<String, Object> body = new LinkedHashMap<>();
        boolean db;
        try {
            db = Integer.valueOf(1).equals(jdbc.sql("SELECT 1").query(Integer.class).single());
        } catch (RuntimeException e) {
            db = false;
        }
        body.put("status", db ? "ok" : "error");
        body.put("version", version);
        if (!db) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(body);
        }
        if (props.hosted()) {
            return ResponseEntity.ok(body);
        }
        var snap = status.snapshot(local.tenant().id());
        Map<String, Object> components = new LinkedHashMap<>();
        for (ComponentStatus c : snap.components()) {
            components.put(c.name(), Map.of("state", c.state().name(), "detail", c.detail() == null ? "" : c.detail()));
        }
        body.put("tenant", snap.tenantName());
        body.put("documents", snap.documents());
        body.put("questions", snap.questions());
        body.put("components", components);
        return ResponseEntity.ok(body);
    }
}
