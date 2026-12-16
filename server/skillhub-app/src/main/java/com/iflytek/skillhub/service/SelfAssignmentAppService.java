package com.iflytek.skillhub.service;

import com.iflytek.skillhub.domain.audit.AuditDetail;
import com.iflytek.skillhub.domain.audit.AuditLogService;
import com.iflytek.skillhub.domain.review.DesignatedReviewPolicy;
import com.iflytek.skillhub.domain.review.ReviewerRevokeAutopublishService;
import com.iflytek.skillhub.domain.review.SkillReviewerAssignment;
import com.iflytek.skillhub.domain.shared.exception.DomainForbiddenException;
import com.iflytek.skillhub.domain.shared.exception.DomainNotFoundException;
import com.iflytek.skillhub.domain.skill.Skill;
import com.iflytek.skillhub.domain.skill.SkillOwnerAccessPolicy;
import com.iflytek.skillhub.domain.skill.SkillRepository;
import com.iflytek.skillhub.domain.skill.conversion.SkillOwnershipConversionService;
import com.iflytek.skillhub.domain.user.UserAccount;
import com.iflytek.skillhub.domain.user.UserAccountRepository;
import com.iflytek.skillhub.dto.ReviewerAssignmentsResponse;
import com.iflytek.skillhub.observability.RequestIdAccessor;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Self-service designated-reviewer assignment for the responsible user of a template (Skill).
 *
 * <p>The responsible user may assign or revoke only their own reviewer seat; naming any other
 * user is refused with 403. Reviewer-manager and platform-administrator roles keep managing the
 * whole list through the admin endpoints. The ownership check mirrors
 * {@code SkillPublishService.isResponsiblePublisher}: the actor must be responsible for the Skill
 * and must not be restricted by a pending ownership-change conversion.</p>
 *
 * <p>Revoking runs the revoke-triggered system auto-publication in the same transaction while the
 * Skill row is locked, so a concurrent assignment wins and no authored submission is published
 * over a still-active reviewer.</p>
 */
@Service
public class SelfAssignmentAppService {

    private static final Logger log = LoggerFactory.getLogger(SelfAssignmentAppService.class);
    private static final int MAX_USER_ID_LENGTH = 128;

    private final DesignatedReviewPolicy policy;
    private final SkillRepository skills;
    private final SkillOwnerAccessPolicy ownerAccess;
    private final ObjectProvider<SkillOwnershipConversionService> conversionRestriction;
    private final UserAccountRepository accounts;
    private final AuditLogService audit;
    private final RequestIdAccessor requestIds;
    private final Clock clock;
    private final ReviewerRevokeAutopublishService revokeAutopublish;

    public SelfAssignmentAppService(DesignatedReviewPolicy policy,
                                    SkillRepository skills,
                                    SkillOwnerAccessPolicy ownerAccess,
                                    ObjectProvider<SkillOwnershipConversionService> conversionRestriction,
                                    UserAccountRepository accounts,
                                    AuditLogService audit,
                                    RequestIdAccessor requestIds,
                                    Clock clock,
                                    ReviewerRevokeAutopublishService revokeAutopublish) {
        this.policy = policy;
        this.skills = skills;
        this.ownerAccess = ownerAccess;
        this.conversionRestriction = conversionRestriction;
        this.accounts = accounts;
        this.audit = audit;
        this.requestIds = requestIds;
        this.clock = clock;
        this.revokeAutopublish = revokeAutopublish;
    }

    @Transactional
    public ReviewerAssignmentsResponse assignSelf(Long skillId, String requestedUserId, String actorId,
                                                  AuditRequestContext auditContext) {
        Skill skill = requireResponsibleSkill(skillId, actorId, requestedUserId);
        reviewerSelfSeatOnly(requestedUserId, actorId);
        SkillReviewerAssignment assignment = policy.assign(skill.getId(), actorId, actorId, clock.instant());
        Long auditTargetId = assignment != null && assignment.getId() != null ? assignment.getId() : skill.getId();
        audit.record(actorId, "REVIEWER_ASSIGNED", "SKILL_REVIEWER_ASSIGNMENT", auditTargetId,
                requestIds.current(), contextIp(auditContext), contextUserAgent(auditContext),
                AuditDetail.builder().put("skillId", skillId).put("reviewerUserId", actorId).put("self", true).build());
        return selfResponse(skillId, actorId);
    }

    @Transactional
    public ReviewerAssignmentsResponse revokeSelf(Long skillId, String requestedUserId, String actorId,
                                                  AuditRequestContext auditContext) {
        Skill skill = requireResponsibleSkill(skillId, actorId, requestedUserId);
        reviewerSelfSeatOnly(requestedUserId, actorId);
        if (!policy.revoke(skill.getId(), actorId, actorId, clock.instant())) {
            throw new DomainNotFoundException("review.reviewer.notFound", actorId);
        }
        audit.record(actorId, "REVIEWER_REVOKED", "SKILL_REVIEWER_ASSIGNMENT", skill.getId(),
                requestIds.current(), contextIp(auditContext), contextUserAgent(auditContext),
                AuditDetail.builder().put("skillId", skillId).put("reviewerUserId", actorId).put("self", true).build());
        if (revokeAutopublish != null) {
            revokeAutopublish.afterRevoke(skill.getId(), actorId,
                    requestIds.current(), contextIp(auditContext), contextUserAgent(auditContext));
        }
        return selfResponse(skillId, actorId);
    }

    /** The self-service surface only ever reports the caller's own seat, never other reviewers. */
    private ReviewerAssignmentsResponse selfResponse(Long skillId, String actorId) {
        List<SkillReviewerAssignment> own = policy.activeReviewers(skillId).stream()
                .filter(assignment -> actorId.equals(assignment.getReviewerUserId()))
                .toList();
        return response(skillId, own);
    }

    /**
     * The caller's own active seat, used to hydrate the self-assignment control after a reload.
     * Same responsibility rule as the mutations, so the read and the write always describe the
     * same user's seat and nobody else's.
     *
     * <p>This read runs in a {@code readOnly = true} transaction, so it must not issue a
     * pessimistic row lock ({@code findLockedById} renders {@code SELECT … FOR NO KEY UPDATE},
     * which PostgreSQL refuses inside a read-only transaction with SQLSTATE 25006, the live
     * Skill-page 500). Reads resolve without a lock; targetted mutations keep locking below.</p>
     */
    @Transactional(readOnly = true)
    public ReviewerAssignmentsResponse listSelfSeat(Long skillId, String actorId) {
        Skill skill = requireResponsibleSkillForRead(skillId, actorId);
        return selfResponse(skill.getId(), actorId);
    }

    /** Write-path responsibility check; the caller holds the row lock through {@code findLockedById}. */
    private Skill requireResponsibleSkill(Long skillId, String actorId, String requestedUserId) {
        return requireResponsibleSkill(skillId, actorId, true);
    }

    /** Read-path responsibility check; never takes a row lock (read-only transaction). */
    private Skill requireResponsibleSkillForRead(Long skillId, String actorId) {
        return requireResponsibleSkill(skillId, actorId, false);
    }

    private Skill requireResponsibleSkill(Long skillId, String actorId, boolean lock) {
        if (actorId == null || actorId.isBlank()) {
            throw new DomainForbiddenException("error.auth.required");
        }
        if (skillId == null) {
            throw new DomainNotFoundException("error.skill.notFound", skillId);
        }
        Skill skill = (lock ? skills.findLockedById(skillId) : skills.findById(skillId))
                .orElseThrow(() -> new DomainNotFoundException("error.skill.notFound", skillId));
        if (!isResponsiblePublisher(skill, actorId)) {
            log.warn("Refused reviewer self-assignment by a non-responsible user [skillId={}, actorId={}]",
                    skillId, actorId);
            throw new DomainForbiddenException("error.skill.access.denied", skill.getSlug());
        }
        return skill;
    }

    /** Only the caller's own seat may be named; another user is never assignable through self-service. */
    private void reviewerSelfSeatOnly(String requestedUserId, String actorId) {
        if (requestedUserId == null || requestedUserId.isBlank()) {
            return;
        }
        String requested = requestedUserId.strip();
        if (requested.length() > MAX_USER_ID_LENGTH || requested.chars().anyMatch(Character::isISOControl)) {
            throw new DomainForbiddenException("review.selfAssignment.selfOnly");
        }
        if (!requested.equals(actorId)) {
            log.warn("Refused reviewer self-assignment naming another user [actorId={}, requestedUserId={}]",
                    actorId, requested);
            throw new DomainForbiddenException("review.selfAssignment.selfOnly");
        }
    }

    /** Same responsibility rule as SkillPublishService.isResponsiblePublisher. */
    private boolean isResponsiblePublisher(Skill skill, String actorId) {
        if (!ownerAccess.isResponsible(skill, actorId)) {
            return false;
        }
        var conversion = conversionRestriction.getIfAvailable();
        return conversion == null || !conversion.isRestricted(skill, actorId);
    }

    private ReviewerAssignmentsResponse response(Long skillId, List<SkillReviewerAssignment> active) {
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
