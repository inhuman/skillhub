package com.iflytek.skillhub.service;

import com.iflytek.skillhub.auth.rbac.RbacService;
import com.iflytek.skillhub.domain.audit.AuditDetail;
import com.iflytek.skillhub.domain.audit.AuditLogService;
import com.iflytek.skillhub.domain.review.DesignatedReviewPolicy;
import com.iflytek.skillhub.domain.review.ReviewerRevokeAutopublishService;
import com.iflytek.skillhub.domain.review.SkillReviewerAssignment;
import com.iflytek.skillhub.domain.shared.exception.DomainBadRequestException;
import com.iflytek.skillhub.domain.shared.exception.DomainNotFoundException;
import com.iflytek.skillhub.domain.skill.SkillRepository;
import com.iflytek.skillhub.domain.user.UserAccount;
import com.iflytek.skillhub.domain.user.UserAccountRepository;
import com.iflytek.skillhub.dto.ReviewerAssignmentsResponse;
import com.iflytek.skillhub.observability.RequestIdAccessor;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Administrator-only use cases for the per-template designated reviewer list.
 *
 * <p>The platform administrator role is checked from the caller's current roles on every call, so
 * an ordinary author, namespace owner or client token cannot change who may decide a template.</p>
 */
@Service
public class ReviewerAssignmentAppService {

    private static final int MAX_USER_ID_LENGTH = 128;

    private final DesignatedReviewPolicy policy;
    private final SkillRepository skills;
    private final UserAccountRepository accounts;
    private final RbacService rbac;
    private final AuditLogService audit;
    private final RequestIdAccessor requestIds;
    private final Clock clock;
    private final ReviewerRevokeAutopublishService revokeAutopublish;

    public ReviewerAssignmentAppService(DesignatedReviewPolicy policy,
                                        SkillRepository skills,
                                        UserAccountRepository accounts,
                                        RbacService rbac,
                                        AuditLogService audit,
                                        RequestIdAccessor requestIds,
                                        Clock clock,
                                        ReviewerRevokeAutopublishService revokeAutopublish) {
        this.policy = policy;
        this.skills = skills;
        this.accounts = accounts;
        this.rbac = rbac;
        this.audit = audit;
        this.requestIds = requestIds;
        this.clock = clock;
        this.revokeAutopublish = revokeAutopublish;
    }

    @Transactional(readOnly = true)
    public ReviewerAssignmentsResponse list(Long skillId, String actorId) {
        requireAdmin(actorId);
        requireSkill(skillId);
        return response(skillId);
    }

    @Transactional
    public ReviewerAssignmentsResponse assign(Long skillId, String reviewerUserId, String actorId,
                                              AuditRequestContext auditContext) {
        requireAdmin(actorId);
        requireSkill(skillId);
        // Serializes the assignment list with a concurrent publish/revoke of the same Skill.
        lockSkill(skillId);
        String reviewer = requireReviewerUserId(reviewerUserId);
        if (accounts.findById(reviewer).isEmpty()) {
            throw new DomainNotFoundException("error.admin.user.notFound", reviewer);
        }
        SkillReviewerAssignment assignment = policy.assign(skillId, reviewer, actorId, clock.instant());
        audit.record(actorId, "REVIEWER_ASSIGNED", "SKILL_REVIEWER_ASSIGNMENT", assignment.getId(),
                requestIds.current(), contextIp(auditContext), contextUserAgent(auditContext),
                AuditDetail.of("skillId", skillId, "reviewerUserId", reviewer));
        return response(skillId);
    }

    @Transactional
    public ReviewerAssignmentsResponse revoke(Long skillId, String reviewerUserId, String actorId,
                                              AuditRequestContext auditContext) {
        requireAdmin(actorId);
        requireSkill(skillId);
        // Serializes the assignment list with a concurrent publish/assign of the same Skill.
        lockSkill(skillId);
        String reviewer = requireReviewerUserId(reviewerUserId);
        if (!policy.revoke(skillId, reviewer, actorId, clock.instant())) {
            throw new DomainNotFoundException("review.reviewer.notFound", reviewer);
        }
        audit.record(actorId, "REVIEWER_REVOKED", "SKILL_REVIEWER_ASSIGNMENT", skillId,
                requestIds.current(), contextIp(auditContext), contextUserAgent(auditContext),
                AuditDetail.of("skillId", skillId, "reviewerUserId", reviewer));
        autopublishAfterLastReviewerRevoked(skillId, reviewer, auditContext);
        return response(skillId);
    }

    /**
     * Runs the revoke-triggered system publication while the Skill row lock and the revoking
     * transaction are still held, so a concurrent assign that committed first always wins.
     */
    private void autopublishAfterLastReviewerRevoked(Long skillId, String revokedReviewerId,
                                                     AuditRequestContext auditContext) {
        if (revokeAutopublish == null) {
            return;
        }
        revokeAutopublish.afterRevoke(skillId, revokedReviewerId,
                requestIds.current(), contextIp(auditContext), contextUserAgent(auditContext));
    }

    private void requireAdmin(String actorId) {
        policy.assertCanManageReviewers(rbac.getUserRoleCodes(actorId));
    }

    private void requireSkill(Long skillId) {
        if (skillId == null || skills.findById(skillId).isEmpty()) {
            throw new DomainNotFoundException("error.skill.notFound", skillId);
        }
    }

    private void lockSkill(Long skillId) {
        skills.findLockedById(skillId)
                .orElseThrow(() -> new DomainNotFoundException("error.skill.notFound", skillId));
    }

    private String requireReviewerUserId(String reviewerUserId) {
        if (reviewerUserId == null || reviewerUserId.isBlank()) {
            throw new DomainBadRequestException("error.reviewerAssignment.invalidUser");
        }
        String value = reviewerUserId.strip();
        if (value.length() > MAX_USER_ID_LENGTH || value.chars().anyMatch(Character::isISOControl)) {
            throw new DomainBadRequestException("error.reviewerAssignment.invalidUser");
        }
        return value;
    }

    private ReviewerAssignmentsResponse response(Long skillId) {
        List<SkillReviewerAssignment> active = policy.activeReviewers(skillId);
        Map<String, UserAccount> byId = active.isEmpty()
                ? Map.of()
                : accounts.findByIdIn(active.stream()
                        .map(SkillReviewerAssignment::getReviewerUserId)
                        .distinct()
                        .toList())
                .stream()
                .collect(Collectors.toMap(UserAccount::getId, Function.identity(), (first, second) -> first,
                        LinkedHashMap::new));
        List<ReviewerAssignmentsResponse.ReviewerAssignmentItem> items = active.stream()
                .map(assignment -> new ReviewerAssignmentsResponse.ReviewerAssignmentItem(
                        assignment.getReviewerUserId(),
                        byId.get(assignment.getReviewerUserId()) == null
                                ? null : byId.get(assignment.getReviewerUserId()).getDisplayName(),
                        assignment.getAssignedBy(),
                        assignment.getAssignedAt()))
                .toList();
        return new ReviewerAssignmentsResponse(skillId, items);
    }

    private static String contextIp(AuditRequestContext context) {
        return context != null ? context.clientIp() : null;
    }

    private static String contextUserAgent(AuditRequestContext context) {
        return context != null ? context.userAgent() : null;
    }
}
