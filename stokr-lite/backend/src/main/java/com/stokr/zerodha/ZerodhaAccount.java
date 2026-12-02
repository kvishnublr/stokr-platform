package com.stokr.zerodha;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

import java.time.Instant;

/** The Zerodha login used for market data: today's access token and the stored auto-login details. */
@Entity
@Table(name = "broker_accounts")
@Getter
@Setter
public class ZerodhaAccount {

    public static final String BROKER = "ZERODHA";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(name = "broker_name", nullable = false)
    private String brokerName = BROKER;

    /** Zerodha user id (e.g. AB1234). */
    @Column(name = "client_id")
    private String clientId;

    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    @Column(name = "access_token", columnDefinition = "TEXT")
    private String accessToken;

    @Column(name = "token_expiry")
    private Instant tokenExpiry;

    @Column(nullable = false)
    private String status = "ACTIVE";

    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    @Column(name = "zerodha_password", columnDefinition = "TEXT")
    private String password;

    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    @Column(name = "zerodha_totp_secret", columnDefinition = "TEXT")
    private String totpSecret;

    @Column(name = "auto_reconnect")
    private Boolean autoLogin = false;

    @Column(name = "last_auto_reconnect")
    private Instant lastAutoLogin;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @PrePersist
    void onCreate() {
        createdAt = updatedAt = Instant.now();
    }

    @PreUpdate
    void onUpdate() {
        updatedAt = Instant.now();
    }

    public boolean tokenValid() {
        return accessToken != null && tokenExpiry != null && Instant.now().isBefore(tokenExpiry);
    }

    public boolean autoLoginReady() {
        return Boolean.TRUE.equals(autoLogin) && clientId != null && password != null && totpSecret != null;
    }
}
