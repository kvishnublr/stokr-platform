package com.stokr.config;

import com.stokr.auth.AuthRepository;
import com.stokr.auth.AuthRole;
import com.stokr.auth.AuthUser;
import com.stokr.auth.JwtAuthFilter;
import com.stokr.auth.JwtService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Optional;

import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Locks in who may call what. A stub controller stands in for the real ones so the test
 * exercises only the security rules.
 */
@WebMvcTest(controllers = SecurityConfigTest.StubController.class)
@Import({SecurityConfig.class, JwtAuthFilter.class, SecurityConfigTest.Stubs.class})
class SecurityConfigTest {

    @RestController
    static class StubController {
        @GetMapping({"/api/brokers", "/api/backtest/runs", "/api/admin/users", "/api/zerodha/status",
                "/api/brokers/zerodha/callback", "/zerodha/callback", "/actuator/health", "/actuator/env"})
        String ok() { return "ok"; }

        @PostMapping({"/api/auth/login", "/api/admin/kill-switch/activate"})
        String okPost() { return "ok"; }
    }

    @TestConfiguration
    static class Stubs {
        @Bean StubController stubController() { return new StubController(); }
    }

    @Autowired MockMvc mvc;
    @MockitoBean JwtService jwtService;
    @MockitoBean AuthRepository authRepository;

    @BeforeEach
    void tokens() {
        when(jwtService.validateToken("trader")).thenReturn(true);
        when(jwtService.extractEmail("trader")).thenReturn("t@x.in");
        when(authRepository.findByEmail("t@x.in")).thenReturn(Optional.of(
                AuthUser.builder().id(1L).email("t@x.in").passwordHash("h").role(AuthRole.TRADER).enabled(true).build()));
        when(jwtService.validateToken("admin")).thenReturn(true);
        when(jwtService.extractEmail("admin")).thenReturn("a@x.in");
        when(authRepository.findByEmail("a@x.in")).thenReturn(Optional.of(
                AuthUser.builder().id(2L).email("a@x.in").passwordHash("h").role(AuthRole.ADMIN).enabled(true).build()));
    }

    @Test
    void anonymousIsRejectedFromTradingAndAdminApis() throws Exception {
        mvc.perform(get("/api/brokers")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/backtest/runs")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/admin/users")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/zerodha/status")).andExpect(status().isUnauthorized());
        mvc.perform(get("/actuator/env")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/admin/kill-switch/activate")).andExpect(status().isUnauthorized());
    }

    @Test
    void publicEndpointsStayOpen() throws Exception {
        mvc.perform(post("/api/auth/login")).andExpect(status().isOk());
        mvc.perform(get("/api/brokers/zerodha/callback")).andExpect(status().isOk());
        mvc.perform(get("/zerodha/callback")).andExpect(status().isOk());
        mvc.perform(get("/actuator/health")).andExpect(status().isOk());
    }

    @Test
    void traderCanTradeButNotAdminister() throws Exception {
        mvc.perform(get("/api/brokers").header("Authorization", "Bearer trader")).andExpect(status().isOk());
        mvc.perform(get("/api/admin/users").header("Authorization", "Bearer trader")).andExpect(status().isForbidden());
        mvc.perform(get("/api/zerodha/status").header("Authorization", "Bearer trader")).andExpect(status().isForbidden());
    }

    @Test
    void adminCanAdminister() throws Exception {
        mvc.perform(get("/api/admin/users").header("Authorization", "Bearer admin")).andExpect(status().isOk());
    }
}
