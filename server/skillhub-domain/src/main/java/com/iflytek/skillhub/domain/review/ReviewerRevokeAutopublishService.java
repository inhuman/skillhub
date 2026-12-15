package com.iflytek.skillhub.domain.review;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.iflytek.skillhub.domain.audit.AuditDetail;
import com.iflytek.skillhub.domain.audit.AuditLogService;
import com.iflytek.skillhub.domain.event.BusinessEventSnapshot;
import com.iflytek.skillhub.domain.event.ReviewApprovedEvent;
import com.iflytek.skillhub.domain.event.SkillPublishedEvent;
import com.iflytek.skillhub.domain.governance.GovernanceNotificationService;
import com.iflytek.skillhub.domain.skill.Skill;
import com.iflytek.skillhub.domain.skill.SkillRepository;
import com.iflytek.skillhub.domain.skill.SkillVersion;
import com.iflytek.skillhub.domain.skill.SkillVersionRepository;
import com.iflytek.skillhub.domain.skill.SkillVersionStatus;
import com.iflytek.skillhub.domain.skill.metadata.SkillMetadata;
import jakarta.persistence.EntityManager;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Publishes the pending submission left behind when the last active designated reviewer of a
 * template is revoked, as a distinct explicit system path.
 *
 * <p>It is deliberately separate from {@link ReviewService#approveAutomatically}: designated-reviewer
 * mode never runs the team auto-publication path, and this path only fires while holding the Skill
 * row lock inside the revoking transaction, after the active reviewer list was re-read and found
 * empty. The newest pending submission based on the currently published version (or on the first
 * publication when nothing is published yet) is published with
 * {@link ReviewDecisionMethod#SYSTEM_AUTOMATIC} and the submitter stays only the submitter. Every
 * other pending skill-version submission is closed as stale/superseded and never overwrites a
 * published version or moves the latest pointer.</p>
 */
@Service
public class ReviewerRevokeAutopublishService {

    public static final String AUDIT_ACTION = "REVIEWER_REVOKED_AUTOPUBLISH";
    public static final String AUDIT_STALE_ACTION = "REVIEWER_REVOKED_STALE_SUPERSEDED";
    public static final String REASON_STALE_BASE = "Stale base: based on an outdated published version";
    public static final String REASON_SUPERSEDED =
            "Stale base: superseded by a newer submission after reviewer revocation";
    public static final String REASON_NOT_PUBLISHABLE =
            "Stale base: submission cannot be published automatically";

    private static final Logger log = LoggerFactory.getLogger(ReviewerRevokeAutopublishService.class);
    private static final Comparator<ReviewTask> NEWEST_FIRST = Comparator
            .comparing(ReviewTask::getSubmittedAt, Comparator.nullsFirst(Comparator.naturalOrder()))
            .thenComparing(ReviewTask::getId, Comparator.nullsFirst(Comparator.naturalOrder()))
            .reversed();

    private final DesignatedReviewPolicy policy;
    private final ReviewTaskRepository reviewTaskRepository;
    private final SkillVersionRepository skillVersionRepository;
    private final SkillRepository skillRepository;
    private final ApplicationEventPublisher eventPublisher;
    private final GovernanceNotificationService governanceNotificationService;
    private final AuditLogService auditLogService;
    private final ObjectMapper objectMapper;
    private final EntityManager entityManager;
    private final Clock clock;

    public ReviewerRevokeAutopublishService(DesignatedReviewPolicy policy,
                                            ReviewTaskRepository reviewTaskRepository,
                                            SkillVersionRepository skillVersionRepository,
                                            SkillRepository skillRepository,
                                            ApplicationEventPublisher eventPublisher,
                                            GovernanceNotificationService governanceNotificationService,
                                            AuditLogService auditLogService,
                                            ObjectMapper objectMapper,
                                            EntityManager entityManager,
                                            Clock clock) {
        this.policy = policy;
        this.reviewTaskRepository = reviewTaskRepository;
        this.skillVersionRepository = skillVersionRepository;
        this.skillRepository = skillRepository;
        this.eventPublisher = eventPublisher;
        this.governanceNotificationService = governanceNotificationService;
        this.auditLogService = auditLogService;
        this.objectMapper = objectMapper;
        this.entityManager = entityManager;
        this.clock = clock;
    }

    /**
     * Entry point for every revoking caller: runs inside the revoking transaction while the Skill
     * row is locked, and only while designated-reviewer mode is enabled. A revoke in another mode
     * must never publish pending work.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Outcome afterRevoke(Long skillId, String revokedReviewerId,
                               String requestId, String clientIp, String userAgent) {
        if (!policy.isEnabled()) {
            return Outcome.none();
        }
        return onLastReviewerRevoked(skillId, revokedReviewerId, requestId, clientIp, userAgent);
    }

    /**
     * Runs inside the revoking transaction while holding the Skill row lock. Re-reads the active
     * assignment list under that lock so a concurrent assign always wins over auto-publication.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Outcome onLastReviewerRevoked(Long skillId, String revokedReviewerId,
                                         String requestId, String clientIp, String userAgent) {
        if (skillId == null) {
            return Outcome.none();
        }
        // Re-read under the Skill row lock: a concurrent assign that committed first leaves an
        // active reviewer, so nothing is published automatically.
        Skill locked = skillRepository.findLockedById(skillId).orElse(null);
        if (locked == null || !policy.activeReviewers(skillId).isEmpty()) {
            return Outcome.none();
        }

        List<ReviewTask> scopedPending = reviewTaskRepository
                .findBySkillIdAndStatus(skillId, ReviewTaskStatus.PENDING)
                .stream()
                .filter(ReviewerRevokeAutopublishService::isUserSkillVersionTask)
                .toList();
        if (scopedPending.isEmpty()) {
            return Outcome.none();
        }

        Long latestPublished = policy.latestPublishedVersionId(skillId);
        List<ReviewTask> eligible = new ArrayList<>();
        for (ReviewTask task : scopedPending) {
            if (Objects.equals(task.getBaseVersionId(), latestPublished)) {
                eligible.add(task);
            }
        }

        List<ReviewTask> publishable = new ArrayList<>();
        for (ReviewTask task : eligible) {
            SkillVersion version = task.getSkillVersionId() == null
                    ? null
                    : skillVersionRepository.findById(task.getSkillVersionId()).orElse(null);
            if (version != null && Objects.equals(version.getSkillId(), skillId)
                    && version.getStatus() == SkillVersionStatus.PENDING_REVIEW) {
                publishable.add(task);
            }
        }
        publishable.sort(NEWEST_FIRST);

        ReviewTask candidate = publishable.isEmpty() ? null : publishable.getFirst();
        if (candidate != null && otherOwnerPublishedSameSlug(locked)) {
            // Fail closed: keep the revoke but never publish conflicting content or close pending work.
            log.warn("Reviewer-revoke auto-publication skipped on name conflict [skillId={}, reviewTaskId={}]",
                    skillId, candidate.getId());
            return Outcome.none();
        }

        Outcome outcome = Outcome.none();
        if (candidate != null) {
            outcome = publishCandidate(locked, candidate, revokedReviewerId, requestId, clientIp, userAgent);
        }

        List<Long> superseded = new ArrayList<>();
        for (ReviewTask task : scopedPending) {
            if (candidate != null && Objects.equals(task.getId(), candidate.getId())) {
                continue;
            }
            String reason = !Objects.equals(task.getBaseVersionId(), latestPublished)
                    ? REASON_STALE_BASE
                    : (publishable.contains(task) ? REASON_SUPERSEDED : REASON_NOT_PUBLISHABLE);
            if (supersede(task, reason, requestId, clientIp, userAgent)) {
                superseded.add(task.getId());
            }
        }
        return new Outcome(outcome.reviewTaskId(), outcome.skillVersionId(), List.copyOf(superseded));
    }

    private Outcome publishCandidate(Skill locked, ReviewTask task, String revokedReviewerId,
                                     String requestId, String clientIp, String userAgent) {
        Long reviewTaskId = task.getId();
        // Persist the revoke/assignment state before the context-clearing bulk task update.
        entityManager.flush();
        int updated = reviewTaskRepository.updateStatusWithVersion(
                reviewTaskId, ReviewTaskStatus.APPROVED, null, null, task.getVersion());
        if (updated == 0) {
            throw new java.util.ConcurrentModificationException("Review task was modified concurrently");
        }
        reviewTaskRepository.recordDecision(reviewTaskId, ReviewDecisionMethod.SYSTEM_AUTOMATIC, null);
        task.setStatus(ReviewTaskStatus.APPROVED);
        task.setReviewedBy(null);
        task.setReviewComment(null);
        task.setReviewedAt(currentTime());
        task.recordDecision(ReviewDecisionMethod.SYSTEM_AUTOMATIC, null);
        entityManager.detach(task);

        Skill skill = skillRepository.findById(locked.getId())
                .orElseThrow(() -> new IllegalStateException("Skill disappeared during revoke: " + locked.getId()));
        SkillVersion version = skillVersionRepository.findById(task.getSkillVersionId())
                .orElseThrow(() -> new IllegalStateException(
                        "Pending skill version disappeared during revoke: " + task.getSkillVersionId()));
        if (version.getStatus() != SkillVersionStatus.PENDING_REVIEW) {
            throw new java.util.ConcurrentModificationException(
                    "Skill version left pending review concurrently: " + version.getId());
        }

        version.setStatus(SkillVersionStatus.PUBLISHED);
        version.setPublishedAt(currentTime());
        skillVersionRepository.save(version);

        skill.setLatestVersionId(version.getId());
        if (version.getRequestedVisibility() != null) {
            skill.setVisibility(version.getRequestedVisibility());
        }
        applyPublishedMetadata(skill, version);
        skillRepository.save(skill);

        BusinessEventSnapshot snapshot = BusinessEventSnapshot.capture(skill, null, "system", "review");
        eventPublisher.publishEvent(new SkillPublishedEvent(
                skill.getId(), version.getId(), task.getSubmittedBy(), snapshot));
        eventPublisher.publishEvent(new ReviewApprovedEvent(
                task.getId(), skill.getId(), version.getId(),
                null, task.getSubmittedBy(), snapshot, ReviewDecisionMethod.SYSTEM_AUTOMATIC));
        governanceNotificationService.notifyUser(
                task.getSubmittedBy(),
                "REVIEW",
                "REVIEW_TASK",
                reviewTaskId,
                "Review approved automatically",
                AuditDetail.builder()
                        .put("status", "APPROVED")
                        .put("decisionMethod", ReviewDecisionMethod.SYSTEM_AUTOMATIC.name())
                        .build());
        auditLogService.record(null, AUDIT_ACTION, "REVIEW_TASK", reviewTaskId,
                requestId, clientIp, userAgent, AuditDetail.builder()
                        .put("skillId", skill.getId())
                        .put("skillVersionId", version.getId())
                        .put("reviewedBy", null)
                        .put("revokedReviewerId", revokedReviewerId)
                        .put("decisionMethod", ReviewDecisionMethod.SYSTEM_AUTOMATIC.name())
                        .put("reason", "LAST_REVIEWER_REVOKED")
                        .build());
        log.info("Reviewer-revoke automatic publication approved [skillId={}, reviewTaskId={}, versionId={}]",
                skill.getId(), reviewTaskId, version.getId());
        return new Outcome(reviewTaskId, version.getId(), List.of());
    }

    private boolean supersede(ReviewTask task, String reason, String requestId, String clientIp, String userAgent) {
        int updated = reviewTaskRepository.updateStatusWithVersion(
                task.getId(), ReviewTaskStatus.SUPERSEDED, null, reason, task.getVersion());
        if (updated == 0) {
            return false;
        }
        task.setStatus(ReviewTaskStatus.SUPERSEDED);
        task.setReviewedBy(null);
        task.setReviewComment(reason);
        task.setReviewedAt(currentTime());
        entityManager.detach(task);
        if (task.getSkillVersionId() != null) {
            skillVersionRepository.findById(task.getSkillVersionId()).ifPresent(version -> {
                if (version.getStatus() == SkillVersionStatus.PENDING_REVIEW
                        || version.getStatus() == SkillVersionStatus.SCANNING) {
                    version.setStatus(SkillVersionStatus.UPLOADED);
                    skillVersionRepository.save(version);
                }
            });
        }
        auditLogService.record(null, AUDIT_STALE_ACTION, "REVIEW_TASK", task.getId(),
                requestId, clientIp, userAgent, AuditDetail.builder()
                        .put("skillId", task.getSkillId())
                        .put("skillVersionId", task.getSkillVersionId())
                        .put("reason", reason)
                        .build());
        return true;
    }

    private boolean otherOwnerPublishedSameSlug(Skill skill) {
        List<Skill> sameSlug = skillRepository.findByNamespaceIdAndSlug(skill.getNamespaceId(), skill.getSlug());
        if (sameSlug == null) {
            return false;
        }
        for (Skill other : sameSlug) {
            if (Objects.equals(other.getId(), skill.getId())) {
                continue;
            }
            if (!skillVersionRepository.findBySkillIdAndStatus(other.getId(), SkillVersionStatus.PUBLISHED).isEmpty()) {
                return true;
            }
        }
        return false;
    }

    private void applyPublishedMetadata(Skill skill, SkillVersion skillVersion) {
        String metadataJson = skillVersion.getParsedMetadataJson();
        if (metadataJson == null || metadataJson.isBlank()) {
            return;
        }
        try {
            SkillMetadata metadata = objectMapper.readValue(metadataJson, SkillMetadata.class);
            skill.setDisplayName(metadata.displayName());
            skill.setSummary(metadata.shortDescription());
        } catch (Exception e) {
            throw new IllegalStateException("Failed to deserialize skill metadata for automatic publication", e);
        }
    }

    /** Only ordinary user skill-version submissions compete; avatar, visibility, suite and sync rows stay untouched. */
    private static boolean isUserSkillVersionTask(ReviewTask task) {
        return task.getSubjectType() == ReviewSubjectType.SKILL_VERSION
                && task.getOriginType() != ReviewOriginType.GITHUB_SYNC
                && task.getGithubSyncIngestionId() == null
                && task.getSkillVersionId() != null
                && task.getAvatarCandidateId() == null
                && !task.isAvatarRemoval()
                && task.getRequestedVisibility() == null;
    }

    private Instant currentTime() {
        return Instant.now(clock);
    }

    /** Result of one revoke-triggered pass; empty when nothing was published or closed. */
    public record Outcome(Long reviewTaskId, Long skillVersionId, List<Long> supersededTaskIds) {
        public static Outcome none() {
            return new Outcome(null, null, List.of());
        }

        public boolean published() {
            return reviewTaskId != null;
        }
    }
}
