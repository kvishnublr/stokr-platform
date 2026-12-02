package com.stokr.admin;

import com.stokr.config.SecurityUtils;
import com.stokr.risk.KillSwitchService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** Users and the kill switch. Admin only. */
@RestController
@RequestMapping("/api/admin")
@RequiredArgsConstructor
public class AdminController {

    private final AdminUserService users;
    private final KillSwitchService killSwitch;

    @GetMapping("/users")
    public List<com.stokr.auth.AuthUser> users() {
        return users.getAllUsers();
    }

    @PatchMapping("/users/{id}")
    public com.stokr.auth.AuthUser updateUser(@PathVariable Long id, @RequestBody Map<String, Object> req) {
        if (req.get("role") instanceof String role) users.updateRole(id, role);
        if (req.get("enabled") instanceof Boolean enabled) users.updateStatus(id, enabled);
        return users.getUser(id);
    }

    @GetMapping("/kill-switch")
    public Object killSwitch() {
        return killSwitch.getState();
    }

    @PostMapping("/kill-switch/activate")
    public Map<String, Object> activate(@RequestBody Map<String, String> req) {
        killSwitch.activate(SecurityUtils.currentUserId(), req.getOrDefault("reason", "Admin activated"));
        return Map.of("active", true);
    }

    @PostMapping("/kill-switch/deactivate")
    public Map<String, Object> deactivate() {
        killSwitch.deactivate();
        return Map.of("active", false);
    }
}
