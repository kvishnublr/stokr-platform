package com.stokr.broker;

import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

import java.time.Instant;

@Entity
@Table(name = "broker_accounts")
@Getter @Setter
@NoArgsConstructor @AllArgsConstructor
@Builder
public class BrokerAccount {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(name = "broker_name", nullable = false)
    private String brokerName;

    @Column(name = "client_id")
    private String clientId;

    @com.fasterxml.jackson.annotation.JsonProperty(access = com.fasterxml.jackson.annotation.JsonProperty.Access.WRITE_ONLY)
    @Column(name = "access_token", columnDefinition = "TEXT")
    private String accessToken;

    @com.fasterxml.jackson.annotation.JsonProperty(access = com.fasterxml.jackson.annotation.JsonProperty.Access.WRITE_ONLY)
    @Column(name = "refresh_token", columnDefinition = "TEXT")
    private String refreshToken;

    @Column(name = "token_expiry")
    private Instant tokenExpiry;

    @Column(nullable = false)
    @Builder.Default
    private String status = "ACTIVE";

    @com.fasterxml.jackson.annotation.JsonProperty(access = com.fasterxml.jackson.annotation.JsonProperty.Access.WRITE_ONLY)
    @Column(name = "zerodha_password", columnDefinition = "TEXT")
    private String zerodhaPassword;

    @com.fasterxml.jackson.annotation.JsonProperty(access = com.fasterxml.jackson.annotation.JsonProperty.Access.WRITE_ONLY)
    @Column(name = "zerodha_totp_secret", columnDefinition = "TEXT")
    private String zerodhaTotpSecret;

    @com.fasterxml.jackson.annotation.JsonProperty(access = com.fasterxml.jackson.annotation.JsonProperty.Access.WRITE_ONLY)
    @Column(name = "navia_api_key", columnDefinition = "TEXT")
    private String naviaApiKey;

    @com.fasterxml.jackson.annotation.JsonProperty(access = com.fasterxml.jackson.annotation.JsonProperty.Access.WRITE_ONLY)
    @Column(name = "navia_api_secret", columnDefinition = "TEXT")
    private String naviaApiSecret;

    @com.fasterxml.jackson.annotation.JsonProperty(access = com.fasterxml.jackson.annotation.JsonProperty.Access.WRITE_ONLY)
    @Column(name = "mofsl_password", columnDefinition = "TEXT")
    private String mofslPassword;

    @com.fasterxml.jackson.annotation.JsonProperty(access = com.fasterxml.jackson.annotation.JsonProperty.Access.WRITE_ONLY)
    @Column(name = "mofsl_totp_secret", columnDefinition = "TEXT")
    private String mofslTotpSecret;

    @com.fasterxml.jackson.annotation.JsonProperty(access = com.fasterxml.jackson.annotation.JsonProperty.Access.WRITE_ONLY)
    @Column(name = "mofsl_api_key", columnDefinition = "TEXT")
    private String mofslApiKey;

    @com.fasterxml.jackson.annotation.JsonProperty(access = com.fasterxml.jackson.annotation.JsonProperty.Access.WRITE_ONLY)
    @Column(name = "mofsl_api_secret", columnDefinition = "TEXT")
    private String mofslApiSecret;

    @Column(name = "auto_reconnect")
    @Builder.Default
    private Boolean autoReconnect = false;

    @Column(name = "last_auto_reconnect")
    private Instant lastAutoReconnect;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @UpdateTimestamp
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public boolean isTokenExpired() {
        return tokenExpiry != null && Instant.now().isAfter(tokenExpiry);
    }

    // MOFSL DOB stored in refresh_token (unused for TOTP-based brokers)
    public String getMofslDob() { return "MOTILALOSWAL".equals(brokerName) ? refreshToken : null; }
    public void setMofslDob(String dob) { if ("MOTILALOSWAL".equals(brokerName)) this.refreshToken = dob; }
}
