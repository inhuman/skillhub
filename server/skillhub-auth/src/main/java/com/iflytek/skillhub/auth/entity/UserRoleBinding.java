package com.iflytek.skillhub.auth.entity;

import jakarta.persistence.*;
import java.time.Clock;
import java.time.Instant;

@Entity
@Table(name = "user_role_binding",
       uniqueConstraints = @UniqueConstraint(columnNames = {"user_id", "role_id"}))
public class UserRoleBinding {
    public static final String SOURCE_MANUAL = "manual";
    public static final String SOURCE_LDAP = "ldap";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "user_id", nullable = false)
    private String userId;

    @ManyToOne(fetch = FetchType.EAGER)
    @JoinColumn(name = "role_id", nullable = false)
    private Role role;

    @Column(name = "grant_source", nullable = false, length = 16)
    private String grantSource = SOURCE_MANUAL;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    protected UserRoleBinding() {}

    public UserRoleBinding(String userId, Role role) {
        this(userId, role, SOURCE_MANUAL);
    }

    public UserRoleBinding(String userId, Role role, String grantSource) {
        this.userId = userId;
        this.role = role;
        this.grantSource = validatedSource(grantSource);
    }

    private static String validatedSource(String source) {
        if (!SOURCE_MANUAL.equals(source) && !SOURCE_LDAP.equals(source)) {
            throw new IllegalArgumentException("Unsupported role binding grant source");
        }
        return source;
    }

    @PrePersist
    void prePersist() { this.createdAt = Instant.now(Clock.systemUTC()); }

    public Long getId() { return id; }
    public String getUserId() { return userId; }
    public void setUserId(String userId) { this.userId = userId; }
    public Role getRole() { return role; }
    public String getGrantSource() { return grantSource; }
    public void setGrantSource(String grantSource) { this.grantSource = validatedSource(grantSource); }
    public Instant getCreatedAt() { return createdAt; }
}
