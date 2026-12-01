package com.stokr.admin;

import com.stokr.config.SecurityUtils;
import com.stokr.risk.ErrorLogService;
import com.stokr.risk.KillSwitchService;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * Admin endpoints. Every path here requires the ADMIN role (SecurityConfig).
 */
@RestController
@RequestMapping("/api/admin")
@RequiredArgsConstructor
public class AdminController {

    private final AdminUserService userService;
    private final AdminOrderService orderService;
    private final AdminBrokerHealthService brokerHealthService;
    private final KillSwitchService killSwitchService;
    private final ErrorLogService errorLogService;
    private final AuditLogService auditLogService;

    // ========= Dashboard =========

    @GetMapping("/dashboard")
    public ResponseEntity<Map<String, Object>> getDashboard() {
        return ResponseEntity.ok(Map.of(
                "userCount", userService.getUserCount(),
                "orderStats", orderService.getOrderStats(),
                "brokerStats", brokerHealthService.getBrokerStats(),
                "killSwitchActive", killSwitchService.isActive()
        ));
    }

    // ========= Users =========

    @GetMapping("/users")
    public ResponseEntity<?> getAllUsers() {
        return ResponseEntity.ok(userService.getAllUsers());
    }

    @PatchMapping("/users/{id}")
    public ResponseEntity<?> updateUser(@PathVariable Long id, @RequestBody Map<String, Object> req) {
        var admin = SecurityUtils.currentUser();
        com.stokr.auth.AuthUser updated = null;
        StringBuilder desc = new StringBuilder();

        if (req.containsKey("role")) {
            String newRole = (String) req.get("role");
            updated = userService.updateRole(id, newRole);
            desc.append("role→").append(newRole).append(" ");
        }
        if (req.containsKey("enabled")) {
            boolean enabled = (Boolean) req.get("enabled");
            updated = userService.updateStatus(id, enabled);
            desc.append("enabled→").append(enabled);
        }
        if (updated != null) {
            auditLogService.log(admin.getId(), admin.getEmail(), "UPDATE_USER",
                    "USER", String.valueOf(id), desc.toString().trim());
        }
        return ResponseEntity.ok(updated != null ? updated : userService.getUser(id));
    }

    // ========= Orders =========

    @GetMapping("/orders")
    public ResponseEntity<?> getAllOrders(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size) {
        return ResponseEntity.ok(orderService.getAllOrders(PageRequest.of(page, size)));
    }

    @GetMapping("/orders/pending")
    public ResponseEntity<?> getPendingOrders() {
        return ResponseEntity.ok(orderService.getPendingOrders());
    }

    // ========= Broker Health =========

    @GetMapping("/brokers/health")
    public ResponseEntity<?> getBrokerHealth() {
        return ResponseEntity.ok(brokerHealthService.getBrokerHealthStatus());
    }

    // ========= Kill Switch =========

    @PostMapping("/kill-switch/activate")
    public ResponseEntity<Map<String, Object>> activateKillSwitch(@RequestBody Map<String, String> request) {
        var admin = SecurityUtils.currentUser();
        String reason = request.getOrDefault("reason", "Admin activated");
        killSwitchService.activate(admin.getId(), reason);
        auditLogService.log(admin.getId(), admin.getEmail(), "KILL_SWITCH_ACTIVATE",
                "SYSTEM", null, "reason=" + reason);
        return ResponseEntity.ok(Map.of("status", "Kill switch ACTIVATED", "active", true));
    }

    @PostMapping("/kill-switch/deactivate")
    public ResponseEntity<Map<String, Object>> deactivateKillSwitch() {
        var admin = SecurityUtils.currentUser();
        killSwitchService.deactivate();
        auditLogService.log(admin.getId(), admin.getEmail(), "KILL_SWITCH_DEACTIVATE",
                "SYSTEM", null, "Kill switch deactivated");
        return ResponseEntity.ok(Map.of("status", "Kill switch DEACTIVATED", "active", false));
    }

    @GetMapping("/kill-switch")
    public ResponseEntity<?> getKillSwitchState() {
        return ResponseEntity.ok(killSwitchService.getState());
    }

    // ========= Error Logs =========

    @GetMapping("/errors")
    public ResponseEntity<?> getErrors(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size) {
        return ResponseEntity.ok(errorLogService.getErrors(PageRequest.of(page, size)));
    }

    @GetMapping("/errors/{severity}")
    public ResponseEntity<?> getErrorsBySeverity(
            @PathVariable String severity,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size) {
        return ResponseEntity.ok(errorLogService.getErrorsBySeverity(severity, PageRequest.of(page, size)));
    }

    // ========= Audit Logs =========

    @GetMapping("/audit-logs")
    public ResponseEntity<?> getAuditLogs(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size) {
        return ResponseEntity.ok(auditLogService.getAll(PageRequest.of(page, size)));
    }
}
