package com.iflytek.skillhub.domain.review;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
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
import com.iflytek.skillhub.domain.skill.SkillVisibility;
import jakarta.persistence.EntityManager;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;

/**
 * Revoking the last active designated reviewer auto-publishes the newest pending submission on the
 * current published base through an explicit system path, closes every other pending submission as
 * stale, and lets a concurrent assign win under the Skill row lock.
 */
@ExtendWith(MockitoExtension.class)
class ReviewerRevokeAutopublishTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-06-01T10:00:00Z"), ZoneOffset.UTC);
    private static final Long SKILL_ID = 30L;
    private static final Long NAMESPACE_ID = 20L;
    private static final Long BASE_VERSION_ID = 100L;
    private static final Long VERSION_ID = 101L;
    private static final Long TASK_ID = 1L;
    private static final String SUBMITTER = "author";
    private static final String REVOKED = "reviewer";

    @Mock private SkillReviewerAssignmentRepository assignments;
    @Mock private ReviewTaskRepository reviewTaskRepository;
    @Mock private SkillVersionRepository skillVersionRepository;
    @Mock private SkillRepository skillRepository;
    @Mock private ApplicationEventPublisher eventPublisher;
    @Mock private GovernanceNotificationService governanceNotificationService;
    @Mock private AuditLogService auditLogService;
    @Mock private EntityManager entityManager;

    private DesignatedReviewPolicy policy;
    private ReviewerRevokeAutopublishService service;
    private Skill skill;
    private SkillVersion baseVersion;

    @BeforeEach
    void setUp() {
        policy = new DesignatedReviewPolicy(assignments, skillVersionRepository, skillRepository, true);
        service = new ReviewerRevokeAutopublishService(policy, reviewTaskRepository, skillVersionRepository,
                skillRepository, eventPublisher, governanceNotificationService, auditLogService,
                new ObjectMapper(), entityManager, CLOCK);

        skill = new Skill(NAMESPACE_ID, "example-template", "owner", SkillVisibility.PUBLIC);
        setId(skill, SKILL_ID);
        skill.setLatestVersionId(BASE_VERSION_ID);
        baseVersion = publishedVersion(BASE_VERSION_ID, "1.0.0");
    }

    @Test
    void singlePendingOnCurrentBaseIsPublishedSystematicallyAndMovesLatest() {
        SkillVersion proposed = pendingVersion(VERSION_ID, "1.1.0");
        ReviewTask task = pendingTask(TASK_ID, VERSION_ID, BASE_VERSION_ID, SUBMITTER,
                Instant.parse("2026-06-01T09:00:00Z"));
        stubNoActiveReviewers();
        stubPublishedBase();
        stubPendingTasks(task);
        when(skillVersionRepository.findById(VERSION_ID)).thenReturn(Optional.of(proposed));
        when(skillRepository.findById(SKILL_ID)).thenReturn(Optional.of(skill));
        when(skillRepository.findByNamespaceIdAndSlug(NAMESPACE_ID, "example-template")).thenReturn(List.of(skill));
        when(reviewTaskRepository.updateStatusWithVersion(TASK_ID, ReviewTaskStatus.APPROVED, null, null, 1))
                .thenReturn(1);
        when(reviewTaskRepository.recordDecision(TASK_ID, ReviewDecisionMethod.SYSTEM_AUTOMATIC, null)).thenReturn(1);
        when(skillVersionRepository.save(any(SkillVersion.class))).thenAnswer(call -> call.getArgument(0));
        when(skillRepository.save(any(Skill.class))).thenAnswer(call -> call.getArgument(0));

        ReviewerRevokeAutopublishService.Outcome outcome = service.onLastReviewerRevoked(
                SKILL_ID, REVOKED, "req-1", "127.0.0.1", "test-agent");

        assertTrue(outcome.published());
        assertEquals(TASK_ID, outcome.reviewTaskId());
        assertEquals(VERSION_ID, outcome.skillVersionId());
        assertTrue(outcome.supersededTaskIds().isEmpty());

        assertEquals(SkillVersionStatus.PUBLISHED, proposed.getStatus());
        assertEquals(CLOCK.instant(), proposed.getPublishedAt());
        assertEquals(VERSION_ID, skill.getLatestVersionId());
        assertEquals(ReviewTaskStatus.APPROVED, task.getStatus());
        assertNull(task.getReviewedBy());
        assertEquals(ReviewDecisionMethod.SYSTEM_AUTOMATIC, task.getDecisionMethod());

        // The previously published version row is untouched and remains published.
        assertEquals(SkillVersionStatus.PUBLISHED, baseVersion.getStatus());
        assertEquals("1.0.0", baseVersion.getVersion());
        verify(skillVersionRepository, never()).save(baseVersion);

        ArgumentCaptor<Object> events = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher, org.mockito.Mockito.times(2)).publishEvent(events.capture());
        ReviewApprovedEvent approved = events.getAllValues().stream()
                .filter(ReviewApprovedEvent.class::isInstance)
                .map(ReviewApprovedEvent.class::cast)
                .findFirst().orElseThrow();
        assertEquals(ReviewDecisionMethod.SYSTEM_AUTOMATIC, approved.decisionMethod());
        assertNull(approved.reviewerId());
        assertEquals(SUBMITTER, approved.submitterId());
        assertEquals(VERSION_ID, approved.versionId());
        assertEquals("system", approved.snapshot().actorType());
        assertNull(approved.snapshot().actorId());
        SkillPublishedEvent published = events.getAllValues().stream()
                .filter(SkillPublishedEvent.class::isInstance)
                .map(SkillPublishedEvent.class::cast)
                .findFirst().orElseThrow();
        assertEquals(VERSION_ID, published.versionId());
        assertEquals(SUBMITTER, published.publisherId());
        assertEquals("system", published.snapshot().actorType());

        verify(governanceNotificationService).notifyUser(eq(SUBMITTER), eq("REVIEW"), eq("REVIEW_TASK"),
                eq(TASK_ID), eq("Review approved automatically"), anyString());

        ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
        verify(auditLogService).record(isNull(), eq("REVIEWER_REVOKED_AUTOPUBLISH"), eq("REVIEW_TASK"), eq(TASK_ID),
                eq("req-1"), eq("127.0.0.1"), eq("test-agent"), detail.capture());
        assertTrue(detail.getValue().contains("\"decisionMethod\":\"SYSTEM_AUTOMATIC\""));
        assertTrue(detail.getValue().contains("\"skillId\":30"));
        assertTrue(detail.getValue().contains("\"skillVersionId\":101"));
        assertFalse(detail.getValue().contains("\"reviewedBy\":\""));
    }

    @Test
    void multiplePendingPublishesNewestEligibleAndSupersedesTheOlderSubmission() {
        SkillVersion older = pendingVersion(101L, "1.1.0");
        SkillVersion newer = pendingVersion(102L, "1.2.0");
        ReviewTask olderTask = pendingTask(1L, 101L, BASE_VERSION_ID, "author-a",
                Instant.parse("2026-06-01T08:00:00Z"));
        ReviewTask newerTask = pendingTask(2L, 102L, BASE_VERSION_ID, "author-b",
                Instant.parse("2026-06-01T09:30:00Z"));
        stubNoActiveReviewers();
        stubPublishedBase();
        stubPendingTasks(olderTask, newerTask);
        when(skillVersionRepository.findById(101L)).thenReturn(Optional.of(older));
        when(skillVersionRepository.findById(102L)).thenReturn(Optional.of(newer));
        when(skillRepository.findById(SKILL_ID)).thenReturn(Optional.of(skill));
        when(skillRepository.findByNamespaceIdAndSlug(NAMESPACE_ID, "example-template")).thenReturn(List.of(skill));
        when(reviewTaskRepository.updateStatusWithVersion(2L, ReviewTaskStatus.APPROVED, null, null, 1))
                .thenReturn(1);
        when(reviewTaskRepository.recordDecision(2L, ReviewDecisionMethod.SYSTEM_AUTOMATIC, null)).thenReturn(1);
        when(reviewTaskRepository.updateStatusWithVersion(eq(1L), eq(ReviewTaskStatus.SUPERSEDED), isNull(),
                anyString(), eq(1))).thenReturn(1);
        when(skillVersionRepository.save(any(SkillVersion.class))).thenAnswer(call -> call.getArgument(0));

        ReviewerRevokeAutopublishService.Outcome outcome = service.onLastReviewerRevoked(
                SKILL_ID, REVOKED, null, null, null);

        assertEquals(2L, outcome.reviewTaskId());
        assertEquals(List.of(1L), outcome.supersededTaskIds());
        assertEquals(SkillVersionStatus.PUBLISHED, newer.getStatus());
        assertEquals(VERSION_ID + 1, skill.getLatestVersionId());
        // The older eligible submission is closed as stale/superseded and its version returns to UPLOADED.
        assertEquals(ReviewTaskStatus.SUPERSEDED, olderTask.getStatus());
        assertTrue(olderTask.getReviewComment().contains("superseded"));
        assertEquals(SkillVersionStatus.UPLOADED, older.getStatus());
        verify(skillVersionRepository).save(older);
        verify(skillVersionRepository).save(newer);
        verify(reviewTaskRepository, never()).recordDecision(eq(1L), eq(ReviewDecisionMethod.SYSTEM_AUTOMATIC), any());
        ArgumentCaptor<String> olderDetail = ArgumentCaptor.forClass(String.class);
        verify(auditLogService).record(isNull(), eq("REVIEWER_REVOKED_STALE_SUPERSEDED"), eq("REVIEW_TASK"),
                eq(1L), isNull(), isNull(), isNull(), olderDetail.capture());
        assertTrue(olderDetail.getValue().contains("\"reason\""));
    }

    @Test
    void staleBasePendingIsNeverPublishedAndIsClosedAsStaleBase() {
        SkillVersion stale = pendingVersion(VERSION_ID, "1.1.0");
        ReviewTask staleTask = pendingTask(TASK_ID, VERSION_ID, 99L, SUBMITTER,
                Instant.parse("2026-06-01T08:00:00Z"));
        stubNoActiveReviewers();
        stubPublishedBase();
        stubPendingTasks(staleTask);
        when(skillVersionRepository.findById(VERSION_ID)).thenReturn(Optional.of(stale));
        when(reviewTaskRepository.updateStatusWithVersion(eq(TASK_ID), eq(ReviewTaskStatus.SUPERSEDED), isNull(),
                anyString(), eq(1))).thenReturn(1);
        when(skillVersionRepository.save(any(SkillVersion.class))).thenAnswer(call -> call.getArgument(0));

        ReviewerRevokeAutopublishService.Outcome outcome = service.onLastReviewerRevoked(
                SKILL_ID, REVOKED, "req-2", null, null);

        assertFalse(outcome.published());
        assertEquals(List.of(TASK_ID), outcome.supersededTaskIds());
        assertEquals(ReviewTaskStatus.SUPERSEDED, staleTask.getStatus());
        assertEquals(ReviewerRevokeAutopublishService.REASON_STALE_BASE, staleTask.getReviewComment());
        assertEquals(SkillVersionStatus.UPLOADED, stale.getStatus());
        assertEquals(BASE_VERSION_ID, skill.getLatestVersionId());
        assertEquals(SkillVersionStatus.PUBLISHED, baseVersion.getStatus());
        verify(eventPublisher, never()).publishEvent(any());
        verify(governanceNotificationService, never()).notifyUser(anyString(), anyString(), anyString(), anyLong(),
                anyString(), anyString());
        verify(reviewTaskRepository, never()).updateStatusWithVersion(eq(TASK_ID), eq(ReviewTaskStatus.APPROVED),
                any(), any(), anyInt());
    }

    @Test
    void firstPublicationWithNoPublishedVersionPublishesNullBaseTask() {
        skill.setLatestVersionId(null);
        SkillVersion proposed = pendingVersion(VERSION_ID, "1.0.0");
        ReviewTask task = pendingTask(TASK_ID, VERSION_ID, null, SUBMITTER,
                Instant.parse("2026-06-01T09:00:00Z"));
        stubNoActiveReviewers();
        when(skillVersionRepository.findBySkillIdAndStatus(SKILL_ID, SkillVersionStatus.PUBLISHED))
                .thenReturn(List.of());
        when(skillVersionRepository.findById(VERSION_ID)).thenReturn(Optional.of(proposed));
        stubPendingTasks(task);
        when(skillRepository.findById(SKILL_ID)).thenReturn(Optional.of(skill));
        when(skillRepository.findByNamespaceIdAndSlug(NAMESPACE_ID, "example-template")).thenReturn(List.of(skill));
        when(reviewTaskRepository.updateStatusWithVersion(TASK_ID, ReviewTaskStatus.APPROVED, null, null, 1))
                .thenReturn(1);
        when(reviewTaskRepository.recordDecision(TASK_ID, ReviewDecisionMethod.SYSTEM_AUTOMATIC, null)).thenReturn(1);

        ReviewerRevokeAutopublishService.Outcome outcome = service.onLastReviewerRevoked(
                SKILL_ID, REVOKED, null, null, null);

        assertTrue(outcome.published());
        assertEquals(SkillVersionStatus.PUBLISHED, proposed.getStatus());
        assertEquals(VERSION_ID, skill.getLatestVersionId());
    }

    @Test
    void concurrentAssignUnderTheLockWinsAndPreventsAutoPublication() {
        when(skillRepository.findLockedById(SKILL_ID)).thenReturn(Optional.of(skill));
        when(assignments.findBySkillIdAndStatusOrderByAssignedAtAscIdAsc(
                SKILL_ID, SkillReviewerAssignmentStatus.ACTIVE))
                .thenReturn(List.of(new SkillReviewerAssignment(SKILL_ID, "other-reviewer", "admin",
                        Instant.parse("2026-06-01T09:59:00Z"))));

        ReviewerRevokeAutopublishService.Outcome outcome = service.onLastReviewerRevoked(
                SKILL_ID, REVOKED, null, null, null);

        assertFalse(outcome.published());
        assertTrue(outcome.supersededTaskIds().isEmpty());
        verify(reviewTaskRepository, never()).findBySkillIdAndStatus(anyLong(), any());
        verify(reviewTaskRepository, never()).updateStatusWithVersion(anyLong(), any(), any(), any(), anyInt());
        verifyNoInteractions(eventPublisher, auditLogService);
        assertEquals(BASE_VERSION_ID, skill.getLatestVersionId());
    }

    @Test
    void githubSyncAvatarVisibilityAndSuiteTasksStayUntouched() {
        SkillVersion proposed = pendingVersion(VERSION_ID, "1.1.0");
        ReviewTask normal = pendingTask(TASK_ID, VERSION_ID, BASE_VERSION_ID, SUBMITTER,
                Instant.parse("2026-06-01T09:00:00Z"));
        ReviewTask syncTask = ReviewTask.forGithubSyncSkillVersion(102L, SKILL_ID, NAMESPACE_ID, "1.2.0",
                "sync-bot", UUID.randomUUID());
        setId(syncTask, 2L);
        syncTask.captureBaseVersion(BASE_VERSION_ID);
        ReviewTask avatarTask = ReviewTask.forSkillMetadata(SKILL_ID, NAMESPACE_ID, SUBMITTER, 55L);
        setId(avatarTask, 3L);
        ReviewTask visibilityTask = ReviewTask.forVisibility(skill, SkillVisibility.NAMESPACE_ONLY, SUBMITTER);
        setId(visibilityTask, 4L);
        ReviewTask suiteTask = ReviewTask.forSuiteVersion(102L, 77L, NAMESPACE_ID, "1.0.0", SUBMITTER);
        setId(suiteTask, 5L);
        stubNoActiveReviewers();
        stubPublishedBase();
        stubPendingTasks(normal, syncTask, avatarTask, visibilityTask, suiteTask);
        when(skillVersionRepository.findById(VERSION_ID)).thenReturn(Optional.of(proposed));
        when(skillRepository.findById(SKILL_ID)).thenReturn(Optional.of(skill));
        when(skillRepository.findByNamespaceIdAndSlug(NAMESPACE_ID, "example-template")).thenReturn(List.of(skill));
        when(reviewTaskRepository.updateStatusWithVersion(TASK_ID, ReviewTaskStatus.APPROVED, null, null, 1))
                .thenReturn(1);
        when(reviewTaskRepository.recordDecision(TASK_ID, ReviewDecisionMethod.SYSTEM_AUTOMATIC, null)).thenReturn(1);

        ReviewerRevokeAutopublishService.Outcome outcome = service.onLastReviewerRevoked(
                SKILL_ID, REVOKED, null, null, null);

        assertTrue(outcome.published());
        assertEquals(ReviewTaskStatus.PENDING, syncTask.getStatus());
        assertEquals(ReviewTaskStatus.PENDING, avatarTask.getStatus());
        assertEquals(ReviewTaskStatus.PENDING, visibilityTask.getStatus());
        assertEquals(ReviewTaskStatus.PENDING, suiteTask.getStatus());
        verify(reviewTaskRepository, never()).updateStatusWithVersion(eq(2L), any(), any(), any(), anyInt());
        verify(reviewTaskRepository, never()).updateStatusWithVersion(eq(3L), any(), any(), any(), anyInt());
        verify(reviewTaskRepository, never()).updateStatusWithVersion(eq(4L), any(), any(), any(), anyInt());
        verify(reviewTaskRepository, never()).updateStatusWithVersion(eq(5L), any(), any(), any(), anyInt());
    }

    @Test
    void nameConflictWithAnotherPublishedSkillFailsClosed() {
        SkillVersion proposed = pendingVersion(VERSION_ID, "1.1.0");
        ReviewTask task = pendingTask(TASK_ID, VERSION_ID, BASE_VERSION_ID, SUBMITTER,
                Instant.parse("2026-06-01T09:00:00Z"));
        Skill conflicting = new Skill(NAMESPACE_ID, "example-template", "other-owner", SkillVisibility.PUBLIC);
        setId(conflicting, 99L);
        SkillVersion otherPublished = publishedVersion(1000L, "9.9.9");
        stubNoActiveReviewers();
        stubPublishedBase();
        stubPendingTasks(task);
        when(skillVersionRepository.findById(VERSION_ID)).thenReturn(Optional.of(proposed));
        when(skillRepository.findByNamespaceIdAndSlug(NAMESPACE_ID, "example-template"))
                .thenReturn(List.of(skill, conflicting));
        when(skillVersionRepository.findBySkillIdAndStatus(99L, SkillVersionStatus.PUBLISHED))
                .thenReturn(List.of(otherPublished));

        ReviewerRevokeAutopublishService.Outcome outcome = service.onLastReviewerRevoked(
                SKILL_ID, REVOKED, null, null, null);

        assertFalse(outcome.published());
        assertTrue(outcome.supersededTaskIds().isEmpty());
        assertEquals(ReviewTaskStatus.PENDING, task.getStatus());
        assertEquals(SkillVersionStatus.PENDING_REVIEW, proposed.getStatus());
        verify(reviewTaskRepository, never()).updateStatusWithVersion(anyLong(), any(), any(), any(), anyInt());
        verifyNoInteractions(eventPublisher, auditLogService);
    }

    @Test
    void afterRevokePublishesOnlyWhileDesignatedReviewerModeIsEnabled() {
        DesignatedReviewPolicy disabledPolicy = new DesignatedReviewPolicy(
                assignments, skillVersionRepository, skillRepository, false);
        ReviewerRevokeAutopublishService disabledService = new ReviewerRevokeAutopublishService(
                disabledPolicy, reviewTaskRepository, skillVersionRepository, skillRepository,
                eventPublisher, governanceNotificationService, auditLogService,
                new ObjectMapper(), entityManager, CLOCK);

        ReviewerRevokeAutopublishService.Outcome outcome = disabledService.afterRevoke(
                SKILL_ID, REVOKED, null, null, null);

        assertFalse(outcome.published());
        assertTrue(outcome.supersededTaskIds().isEmpty());
        verifyNoInteractions(reviewTaskRepository, eventPublisher, auditLogService,
                governanceNotificationService);
    }

    @Test
    void afterRevokeDelegatesToTheGuardedSystemPathWhenEnabled() {
        SkillVersion proposed = pendingVersion(VERSION_ID, "1.1.0");
        ReviewTask task = pendingTask(TASK_ID, VERSION_ID, BASE_VERSION_ID, SUBMITTER,
                Instant.parse("2026-06-01T09:00:00Z"));
        stubNoActiveReviewers();
        stubPublishedBase();
        stubPendingTasks(task);
        when(skillVersionRepository.findById(VERSION_ID)).thenReturn(Optional.of(proposed));
        when(skillRepository.findById(SKILL_ID)).thenReturn(Optional.of(skill));
        when(skillRepository.findByNamespaceIdAndSlug(NAMESPACE_ID, "example-template")).thenReturn(List.of(skill));
        when(reviewTaskRepository.updateStatusWithVersion(TASK_ID, ReviewTaskStatus.APPROVED, null, null, 1))
                .thenReturn(1);
        when(reviewTaskRepository.recordDecision(TASK_ID, ReviewDecisionMethod.SYSTEM_AUTOMATIC, null)).thenReturn(1);

        ReviewerRevokeAutopublishService.Outcome outcome = service.afterRevoke(SKILL_ID, REVOKED, null, null, null);

        assertTrue(outcome.published());
        assertEquals(VERSION_ID, skill.getLatestVersionId());
    }

    @Test
    void noPendingSubmissionsIsANoOp() {
        stubNoActiveReviewers();
        when(reviewTaskRepository.findBySkillIdAndStatus(SKILL_ID, ReviewTaskStatus.PENDING)).thenReturn(List.of());

        ReviewerRevokeAutopublishService.Outcome outcome = service.onLastReviewerRevoked(
                SKILL_ID, REVOKED, null, null, null);

        assertFalse(outcome.published());
        assertTrue(outcome.supersededTaskIds().isEmpty());
        verifyNoInteractions(eventPublisher, auditLogService, governanceNotificationService);
    }

    @Test
    void publishedMetadataIsAppliedToTheSkillOnAutomaticPublication() {
        SkillVersion proposed = pendingVersion(VERSION_ID, "1.1.0");
        proposed.setParsedMetadataJson("""
                {"name":"example-template","description":"Fresh summary","version":"1.1.0",
                 "body":"Body","frontmatter":{"metadata":{"display-name":"Fresh Title"}}}
                """);
        ReviewTask task = pendingTask(TASK_ID, VERSION_ID, BASE_VERSION_ID, SUBMITTER,
                Instant.parse("2026-06-01T09:00:00Z"));
        stubNoActiveReviewers();
        stubPublishedBase();
        stubPendingTasks(task);
        when(skillVersionRepository.findById(VERSION_ID)).thenReturn(Optional.of(proposed));
        when(skillRepository.findById(SKILL_ID)).thenReturn(Optional.of(skill));
        when(skillRepository.findByNamespaceIdAndSlug(NAMESPACE_ID, "example-template")).thenReturn(List.of(skill));
        when(reviewTaskRepository.updateStatusWithVersion(TASK_ID, ReviewTaskStatus.APPROVED, null, null, 1))
                .thenReturn(1);
        when(reviewTaskRepository.recordDecision(TASK_ID, ReviewDecisionMethod.SYSTEM_AUTOMATIC, null)).thenReturn(1);

        ReviewerRevokeAutopublishService.Outcome outcome = service.onLastReviewerRevoked(
                SKILL_ID, REVOKED, null, null, null);

        assertTrue(outcome.published());
        assertEquals("Fresh Title", skill.getDisplayName());
        assertEquals("Fresh summary", skill.getSummary());
    }

    @Test
    void concurrentSettlementOfTheCandidateFailsInsteadOfPublishingTwice() {
        SkillVersion proposed = pendingVersion(VERSION_ID, "1.1.0");
        ReviewTask task = pendingTask(TASK_ID, VERSION_ID, BASE_VERSION_ID, SUBMITTER,
                Instant.parse("2026-06-01T09:00:00Z"));
        stubNoActiveReviewers();
        stubPublishedBase();
        stubPendingTasks(task);
        when(skillVersionRepository.findById(VERSION_ID)).thenReturn(Optional.of(proposed));
        when(skillRepository.findByNamespaceIdAndSlug(NAMESPACE_ID, "example-template")).thenReturn(List.of(skill));
        when(reviewTaskRepository.updateStatusWithVersion(TASK_ID, ReviewTaskStatus.APPROVED, null, null, 1))
                .thenReturn(0);

        org.junit.jupiter.api.Assertions.assertThrows(java.util.ConcurrentModificationException.class,
                () -> service.onLastReviewerRevoked(SKILL_ID, REVOKED, null, null, null));

        verifyNoInteractions(eventPublisher, auditLogService);
        assertEquals(SkillVersionStatus.PENDING_REVIEW, proposed.getStatus());
        assertEquals(BASE_VERSION_ID, skill.getLatestVersionId());
    }

    private void stubNoActiveReviewers() {
        when(skillRepository.findLockedById(SKILL_ID)).thenReturn(Optional.of(skill));
        when(assignments.findBySkillIdAndStatusOrderByAssignedAtAscIdAsc(
                SKILL_ID, SkillReviewerAssignmentStatus.ACTIVE)).thenReturn(List.of());
    }

    private void stubPublishedBase() {
        when(skillVersionRepository.findBySkillIdAndStatus(SKILL_ID, SkillVersionStatus.PUBLISHED))
                .thenReturn(List.of(baseVersion));
    }

    private void stubPendingTasks(ReviewTask... tasks) {
        when(reviewTaskRepository.findBySkillIdAndStatus(SKILL_ID, ReviewTaskStatus.PENDING))
                .thenReturn(new ArrayList<>(List.of(tasks)));
    }

    private ReviewTask pendingTask(Long id, Long versionId, Long baseVersionId, String submitter,
                                   Instant submittedAt) {
        ReviewTask task = new ReviewTask(versionId, SKILL_ID, NAMESPACE_ID, "1.1.0", submitter);
        setId(task, id);
        task.captureOwnershipRevision(0);
        task.captureBaseVersion(baseVersionId);
        setSubmittedAt(task, submittedAt);
        return task;
    }

    private SkillVersion pendingVersion(Long id, String version) {
        SkillVersion value = new SkillVersion(SKILL_ID, version, SUBMITTER);
        setId(value, id);
        value.setStatus(SkillVersionStatus.PENDING_REVIEW);
        return value;
    }

    private SkillVersion publishedVersion(Long id, String version) {
        SkillVersion value = new SkillVersion(SKILL_ID, version, "owner");
        setId(value, id);
        value.setStatus(SkillVersionStatus.PUBLISHED);
        value.setPublishedAt(Instant.parse("2026-05-01T10:00:00Z"));
        return value;
    }

    private static void setSubmittedAt(ReviewTask task, Instant submittedAt) {
        try {
            var field = ReviewTask.class.getDeclaredField("submittedAt");
            field.setAccessible(true);
            field.set(task, submittedAt);
        } catch (ReflectiveOperationException error) {
            throw new AssertionError(error);
        }
    }

    private static void setId(Object target, Long id) {
        try {
            var field = target.getClass().getDeclaredField("id");
            field.setAccessible(true);
            field.set(target, id);
        } catch (ReflectiveOperationException error) {
            throw new AssertionError(error);
        }
    }
}
