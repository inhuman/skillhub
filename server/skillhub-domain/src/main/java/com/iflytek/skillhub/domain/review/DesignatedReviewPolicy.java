package com.iflytek.skillhub.domain.review;

import com.iflytek.skillhub.domain.shared.exception.DomainConflictException;
import com.iflytek.skillhub.domain.shared.exception.DomainForbiddenException;
import com.iflytek.skillhub.domain.skill.Skill;
import com.iflytek.skillhub.domain.skill.SkillRepository;
import com.iflytek.skillhub.domain.skill.SkillVersion;
import com.iflytek.skillhub.domain.skill.SkillVersionRepository;
import com.iflytek.skillhub.domain.skill.SkillVersionStatus;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Single owner of the designated-reviewer publication policy.
 *
 * <p>When enabled, a template version is published only by one explicit approval from a reviewer
 * that a platform administrator assigned to that template. Platform and namespace roles do not
 * grant review rights on their own: an administrator who is not assigned to the template cannot
 * approve it. The reviewer list is read live, so a revoked reviewer or a changed list applies to
 * pending decisions immediately. Every version's approval is checked against the published version
 * it was proposed on; a stale base conflicts instead of overwriting newer work.</p>
 */
@Component
public class DesignatedReviewPolicy {

    public static final String ADMIN_ROLE = "SUPER_ADMIN";
    public static final String REVIEWER_MANAGER_ROLE = "REVIEWER_MANAGER";
    public static final String OVERSIGHT_ROLE = "SKILL_ADMIN";

    private final SkillReviewerAssignmentRepository assignments;
    private final SkillVersionRepository skillVersions;
    private final SkillRepository skills;
    private final boolean enabled;

    public DesignatedReviewPolicy(
            SkillReviewerAssignmentRepository assignments,
            SkillVersionRepository skillVersions,
            SkillRepository skills) {
        this(assignments, skillVersions, skills, true);
    }

    @Autowired
    public DesignatedReviewPolicy(
            SkillReviewerAssignmentRepository assignments,
            SkillVersionRepository skillVersions,
            SkillRepository skills,
            @Value("${skillhub.review.designated-reviewers-enabled:true}") boolean enabled) {
        this.assignments = Objects.requireNonNull(assignments, "assignments");
        this.skillVersions = Objects.requireNonNull(skillVersions, "skillVersions");
        this.skills = Objects.requireNonNull(skills, "skills");
        this.enabled = enabled;
    }

    public boolean isEnabled() {
        return enabled;
    }

    /** Only the platform administrator may manage accounts and platform settings. */
    public boolean isAdmin(Set<String> platformRoles) {
        return platformRoles != null && platformRoles.contains(ADMIN_ROLE);
    }

    /** Reviewer managers manage the designated reviewer lists without user-management authority. */
    public boolean isReviewerManager(Set<String> platformRoles) {
        return platformRoles != null && platformRoles.contains(REVIEWER_MANAGER_ROLE);
    }

    /** Platform review administrators may read every review task for oversight, but not decide it. */
    public boolean isOversight(Set<String> platformRoles) {
        return platformRoles != null
                && (platformRoles.contains(ADMIN_ROLE)
                || platformRoles.contains(OVERSIGHT_ROLE)
                || platformRoles.contains(REVIEWER_MANAGER_ROLE));
    }

    /** Both the platform administrator and a reviewer manager may assign or revoke reviewers. */
    public void assertCanManageReviewers(Set<String> platformRoles) {
        if (!isAdmin(platformRoles) && !isReviewerManager(platformRoles)) {
            throw new DomainForbiddenException("review.reviewer.adminOnly");
        }
    }

    public boolean isAssignedReviewer(Long skillId, String userId) {
        return skillId != null && userId != null && !userId.isBlank()
                && assignments.existsBySkillIdAndReviewerUserIdAndStatus(
                        skillId, userId, SkillReviewerAssignmentStatus.ACTIVE);
    }

    public boolean hasActiveAssignments(String userId) {
        return userId != null && !userId.isBlank()
                && assignments.existsByReviewerUserIdAndStatus(userId, SkillReviewerAssignmentStatus.ACTIVE);
    }

    public List<SkillReviewerAssignment> activeReviewers(Long skillId) {
        return assignments.findBySkillIdAndStatusOrderByAssignedAtAscIdAsc(
                skillId, SkillReviewerAssignmentStatus.ACTIVE);
    }

    /** A template requires explicit review while at least one reviewer is actively assigned. */
    public boolean requiresReview(Long skillId) {
        return skillId != null && !activeReviewers(skillId).isEmpty();
    }

    /** Namespace scope used to render the review center for an assigned reviewer. */
    public List<Long> assignedNamespaceIds(String userId) {
        if (userId == null || userId.isBlank()) {
            return List.of();
        }
        return assignments.findActiveSkillIdsByReviewerUserId(userId).stream()
                .map(skills::findById)
                .flatMap(java.util.Optional::stream)
                .map(Skill::getNamespaceId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
    }

    public SkillReviewerAssignment assign(Long skillId, String reviewerUserId, String assignedBy, Instant now) {
        Objects.requireNonNull(skillId, "skillId");
        String reviewer = requireText(reviewerUserId, "reviewerUserId");
        String actor = requireText(assignedBy, "assignedBy");
        Objects.requireNonNull(now, "now");
        SkillReviewerAssignment existing = assignments
                .findBySkillIdAndReviewerUserId(skillId, reviewer)
                .orElse(null);
        if (existing != null) {
            if (existing.isActive()) {
                return existing;
            }
            existing.reassign(actor, now);
            return assignments.save(existing);
        }
        return assignments.save(new SkillReviewerAssignment(skillId, reviewer, actor, now));
    }

    /** Revokes an active assignment. Returns false when the user was not an active reviewer. */
    public boolean revoke(Long skillId, String reviewerUserId, String revokedBy, Instant now) {
        Objects.requireNonNull(skillId, "skillId");
        String reviewer = requireText(reviewerUserId, "reviewerUserId");
        String actor = requireText(revokedBy, "revokedBy");
        Objects.requireNonNull(now, "now");
        SkillReviewerAssignment existing = assignments
                .findBySkillIdAndReviewerUserId(skillId, reviewer)
                .filter(SkillReviewerAssignment::isActive)
                .orElse(null);
        if (existing == null) {
            return false;
        }
        existing.revoke(actor, now);
        assignments.save(existing);
        return true;
    }

    /** Current latest published version of a Skill, or null when nothing is published yet. */
    public Long latestPublishedVersionId(Long skillId) {
        if (skillId == null) {
            return null;
        }
        Comparator<SkillVersion> newestPublished = Comparator
                .comparing(SkillVersion::getPublishedAt, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(SkillVersion::getCreatedAt, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(SkillVersion::getId, Comparator.nullsLast(Comparator.naturalOrder()));
        return skillVersions.findBySkillIdAndStatus(skillId, SkillVersionStatus.PUBLISHED).stream()
                .max(newestPublished)
                .map(SkillVersion::getId)
                .orElse(null);
    }

    /**
     * Rejects approval when a newer version has been published since this task was submitted.
     * A task with no recorded base (first publication) conflicts once any version is published.
     */
    public void assertBaseVersionCurrent(ReviewTask task) {
        if (task == null || task.getSubjectType() != ReviewSubjectType.SKILL_VERSION) {
            return;
        }
        Long latest = latestPublishedVersionId(task.getSkillId());
        Long base = task.getBaseVersionId();
        if (Objects.equals(base, latest)) {
            return;
        }
        throw new DomainConflictException(
                "review.approve.staleBase",
                versionLabel(base),
                versionLabel(latest));
    }

    private String versionLabel(Long versionId) {
        if (versionId == null) {
            return "none";
        }
        return skillVersions.findById(versionId)
                .map(SkillVersion::getVersion)
                .orElse(String.valueOf(versionId));
    }

    public List<String> reviewerUserIds(Long skillId) {
        return activeReviewers(skillId).stream()
                .map(SkillReviewerAssignment::getReviewerUserId)
                .collect(Collectors.toList());
    }

    private static String requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " is required");
        }
        return value.strip();
    }
}
