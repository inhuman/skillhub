package com.iflytek.skillhub.domain.review;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.time.Instant;
import java.util.Objects;

/**
 * One administrator-designated reviewer for a template (Skill) across all of its versions.
 *
 * <p>The list belongs to a single Skill. Every version is approved against the list in force
 * at decision time, so adding or revoking a reviewer before a decision changes who may decide
 * that version; it never rewrites an earlier decision.</p>
 */
@Entity
@Table(
        name = "skill_reviewer_assignment",
        uniqueConstraints = @UniqueConstraint(
                name = "uq_skill_reviewer_assignment",
                columnNames = {"skill_id", "reviewer_user_id"}
        )
)
public class SkillReviewerAssignment {

    private static final int MAX_USER_ID_LENGTH = 128;

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "skill_id", nullable = false)
    private Long skillId;

    @Column(name = "reviewer_user_id", nullable = false, length = MAX_USER_ID_LENGTH)
    private String reviewerUserId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private SkillReviewerAssignmentStatus status = SkillReviewerAssignmentStatus.ACTIVE;

    @Column(name = "assigned_by", nullable = false, length = MAX_USER_ID_LENGTH)
    private String assignedBy;

    @Column(name = "assigned_at", nullable = false)
    private Instant assignedAt;

    @Column(name = "revoked_by", length = MAX_USER_ID_LENGTH)
    private String revokedBy;

    @Column(name = "revoked_at")
    private Instant revokedAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected SkillReviewerAssignment() {
    }

    public SkillReviewerAssignment(Long skillId, String reviewerUserId, String assignedBy, Instant assignedAt) {
        this.skillId = Objects.requireNonNull(skillId, "skillId");
        this.reviewerUserId = requireUserId(reviewerUserId, "reviewerUserId");
        this.assignedBy = requireUserId(assignedBy, "assignedBy");
        this.assignedAt = Objects.requireNonNull(assignedAt, "assignedAt");
        this.createdAt = assignedAt;
        this.updatedAt = assignedAt;
    }

    /** Restores an assignment that was revoked earlier; the original creation time is kept. */
    public void reassign(String assignedBy, Instant now) {
        this.assignedBy = requireUserId(assignedBy, "assignedBy");
        this.assignedAt = Objects.requireNonNull(now, "now");
        this.status = SkillReviewerAssignmentStatus.ACTIVE;
        this.revokedBy = null;
        this.revokedAt = null;
        this.updatedAt = now;
    }

    public void revoke(String revokedBy, Instant now) {
        if (status == SkillReviewerAssignmentStatus.REVOKED) {
            return;
        }
        this.status = SkillReviewerAssignmentStatus.REVOKED;
        this.revokedBy = requireUserId(revokedBy, "revokedBy");
        this.revokedAt = Objects.requireNonNull(now, "now");
        this.updatedAt = now;
    }

    public boolean isActive() {
        return status == SkillReviewerAssignmentStatus.ACTIVE;
    }

    private static String requireUserId(String value, String field) {
        if (value == null || value.isBlank() || value.length() > MAX_USER_ID_LENGTH
                || value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException(field + " is invalid");
        }
        return value;
    }

    public Long getId() {
        return id;
    }

    public Long getSkillId() {
        return skillId;
    }

    public String getReviewerUserId() {
        return reviewerUserId;
    }

    public SkillReviewerAssignmentStatus getStatus() {
        return status;
    }

    public String getAssignedBy() {
        return assignedBy;
    }

    public Instant getAssignedAt() {
        return assignedAt;
    }

    public String getRevokedBy() {
        return revokedBy;
    }

    public Instant getRevokedAt() {
        return revokedAt;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}
