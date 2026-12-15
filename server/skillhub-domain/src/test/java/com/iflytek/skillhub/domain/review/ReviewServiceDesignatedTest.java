package com.iflytek.skillhub.domain.review;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
import com.iflytek.skillhub.domain.event.SkillPublishedEvent;
import com.iflytek.skillhub.domain.governance.GovernanceNotificationService;
import com.iflytek.skillhub.domain.namespace.Namespace;
import com.iflytek.skillhub.domain.namespace.NamespaceRepository;
import com.iflytek.skillhub.domain.namespace.NamespaceStatus;
import com.iflytek.skillhub.domain.shared.exception.DomainBadRequestException;
import com.iflytek.skillhub.domain.shared.exception.DomainConflictException;
import com.iflytek.skillhub.domain.shared.exception.DomainForbiddenException;
import com.iflytek.skillhub.domain.skill.Skill;
import com.iflytek.skillhub.domain.skill.SkillOwnerAccessPolicy;
import com.iflytek.skillhub.domain.skill.SkillRepository;
import com.iflytek.skillhub.domain.skill.SkillVersion;
import com.iflytek.skillhub.domain.skill.SkillVersionRepository;
import com.iflytek.skillhub.domain.skill.SkillVersionStatus;
import com.iflytek.skillhub.domain.skill.SkillVisibility;
import com.iflytek.skillhub.domain.skill.service.SkillGovernanceService;
import jakarta.persistence.EntityManager;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;

/**
 * Designated-reviewer publication policy: only a currently assigned reviewer may decide a template
 * version; one explicit approval publishes the new version and moves latest; prior published
 * versions stay untouched; stale bases conflict instead of overwriting newer work.
 */
@ExtendWith(MockitoExtension.class)
class ReviewServiceDesignatedTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-06-01T10:00:00Z"), ZoneOffset.UTC);
    private static final Long SKILL_ID = 30L;
    private static final Long NAMESPACE_ID = 20L;
    private static final Long TASK_ID = 1L;
    private static final Long VERSION_ID = 101L;
    private static final Long BASE_VERSION_ID = 100L;
    private static final String SUBMITTER = "author";
    private static final String REVIEWER = "reviewer";
    private static final String ADMIN = "admin";
    private static final String COMMENT = "Reviewed and ready to publish";

    @Mock private ReviewTaskRepository reviewTaskRepository;
    @Mock private SkillVersionRepository skillVersionRepository;
    @Mock private SkillRepository skillRepository;
    @Mock private NamespaceRepository namespaceRepository;
    @Mock private ReviewPermissionChecker permissionChecker;
    @Mock private ApplicationEventPublisher eventPublisher;
    @Mock private SkillGovernanceService skillGovernanceService;
    @Mock private GovernanceNotificationService governanceNotificationService;
    @Mock private EntityManager entityManager;
    @Mock private SkillReviewerAssignmentRepository assignments;

    private ReviewService reviewService;
    private DesignatedReviewPolicy policy;
    private Skill skill;
    private Namespace namespace;
    private SkillVersion baseVersion;

    @BeforeEach
    void setUp() {
        policy = new DesignatedReviewPolicy(assignments, skillVersionRepository, skillRepository, true);
        reviewService = new ReviewService(mock(SkillOwnerAccessPolicy.class), reviewTaskRepository,
                skillVersionRepository, skillRepository, namespaceRepository, permissionChecker, eventPublisher,
                new ObjectMapper(), skillGovernanceService, governanceNotificationService, entityManager, CLOCK);
        reviewService.setDesignatedReviewPolicy(policy);

        namespace = new Namespace("global", "Global", "owner");
        setId(namespace, NAMESPACE_ID);
        namespace.setStatus(NamespaceStatus.ACTIVE);
        org.mockito.Mockito.lenient().when(namespaceRepository.findById(NAMESPACE_ID))
                .thenReturn(Optional.of(namespace));

        skill = new Skill(NAMESPACE_ID, "example-template", "owner", SkillVisibility.PUBLIC);
        setId(skill, SKILL_ID);
        skill.setLatestVersionId(BASE_VERSION_ID);

        baseVersion = publishedVersion(BASE_VERSION_ID, "1.0.0");
    }

    @Test
    void assignedReviewerApprovalPublishesNewVersionAndMovesLatest() {
        SkillVersion proposed = pendingVersion(VERSION_ID, "1.1.0");
        ReviewTask task = pendingTask(BASE_VERSION_ID);
        stubDecision(task, proposed, List.of(baseVersion));
        when(assignments.existsBySkillIdAndReviewerUserIdAndStatus(
                SKILL_ID, REVIEWER, SkillReviewerAssignmentStatus.ACTIVE)).thenReturn(true);
        when(skillVersionRepository.save(any(SkillVersion.class))).thenAnswer(call -> call.getArgument(0));

        ReviewTask decided = reviewService.approveReview(TASK_ID, REVIEWER, COMMENT, Map.of(), Set.of());

        assertEquals(ReviewTaskStatus.APPROVED, decided.getStatus());
        assertEquals(SkillVersionStatus.PUBLISHED, proposed.getStatus());
        assertEquals(VERSION_ID, skill.getLatestVersionId());
        assertEquals(SkillVersionStatus.PUBLISHED, baseVersion.getStatus());
        assertEquals("1.0.0", baseVersion.getVersion());
        verify(skillVersionRepository, never()).save(baseVersion);
        verify(skillVersionRepository).save(proposed);
        verify(eventPublisher).publishEvent(any(SkillPublishedEvent.class));
        verifyNoInteractions(permissionChecker);
    }

    @Test
    void platformAdminWithoutAssignmentCannotApprove() {
        SkillVersion proposed = pendingVersion(VERSION_ID, "1.1.0");
        ReviewTask task = pendingTask(BASE_VERSION_ID);
        when(reviewTaskRepository.findById(TASK_ID)).thenReturn(Optional.of(task));
        when(skillRepository.findLockedById(SKILL_ID)).thenReturn(Optional.empty());
        when(assignments.existsBySkillIdAndReviewerUserIdAndStatus(
                SKILL_ID, ADMIN, SkillReviewerAssignmentStatus.ACTIVE)).thenReturn(false);

        DomainForbiddenException error = assertThrows(DomainForbiddenException.class,
                () -> reviewService.approveReview(TASK_ID, ADMIN, COMMENT, Map.of(), Set.of("SUPER_ADMIN")));

        assertEquals("review.no_permission", error.messageCode());
        verify(reviewTaskRepository, never()).updateStatusWithVersion(
                anyLong(), any(), any(), any(), anyInt());
        verify(skillVersionRepository, never()).save(any());
        verifyNoInteractions(permissionChecker);
    }

    @Test
    void authorAssignedAsReviewerCanApproveOnlyExplicitly() {
        SkillVersion proposed = pendingVersion(VERSION_ID, "1.1.0");
        ReviewTask task = pendingTask(BASE_VERSION_ID);
        task = new ReviewTask(VERSION_ID, SKILL_ID, NAMESPACE_ID, "1.1.0", SUBMITTER);
        setId(task, TASK_ID);
        task.captureOwnershipRevision(0);
        task.captureBaseVersion(BASE_VERSION_ID);
        stubDecision(task, proposed, List.of(baseVersion));
        when(assignments.existsBySkillIdAndReviewerUserIdAndStatus(
                SKILL_ID, SUBMITTER, SkillReviewerAssignmentStatus.ACTIVE)).thenReturn(true);
        when(skillVersionRepository.save(any(SkillVersion.class))).thenAnswer(call -> call.getArgument(0));

        ReviewTask decided = reviewService.approveReview(TASK_ID, SUBMITTER, COMMENT, Map.of(), Set.of());

        assertEquals(ReviewTaskStatus.APPROVED, decided.getStatus());
        assertEquals(SkillVersionStatus.PUBLISHED, proposed.getStatus());
    }

    @Test
    void unassignedAuthorCannotApproveOwnProposal() {
        ReviewTask task = pendingTask(BASE_VERSION_ID);
        task = new ReviewTask(VERSION_ID, SKILL_ID, NAMESPACE_ID, "1.1.0", SUBMITTER);
        setId(task, TASK_ID);
        task.captureOwnershipRevision(0);
        task.captureBaseVersion(BASE_VERSION_ID);
        when(reviewTaskRepository.findById(TASK_ID)).thenReturn(Optional.of(task));
        when(skillRepository.findLockedById(SKILL_ID)).thenReturn(Optional.empty());
        when(assignments.existsBySkillIdAndReviewerUserIdAndStatus(
                SKILL_ID, SUBMITTER, SkillReviewerAssignmentStatus.ACTIVE)).thenReturn(false);

        assertThrows(DomainForbiddenException.class,
                () -> reviewService.approveReview(TASK_ID, SUBMITTER, COMMENT, Map.of(), Set.of()));
        verify(reviewTaskRepository, never()).updateStatusWithVersion(anyLong(), any(), any(), any(), anyInt());
    }

    @Test
    void reviewerManagerWithoutAssignmentCannotApprove() {
        SkillVersion proposed = pendingVersion(VERSION_ID, "1.1.0");
        ReviewTask task = pendingTask(BASE_VERSION_ID);
        when(reviewTaskRepository.findById(TASK_ID)).thenReturn(Optional.of(task));
        when(skillRepository.findLockedById(SKILL_ID)).thenReturn(Optional.empty());
        when(assignments.existsBySkillIdAndReviewerUserIdAndStatus(
                SKILL_ID, "manager", SkillReviewerAssignmentStatus.ACTIVE)).thenReturn(false);

        DomainForbiddenException error = assertThrows(DomainForbiddenException.class,
                () -> reviewService.approveReview(TASK_ID, "manager", COMMENT, Map.of(), Set.of("REVIEWER_MANAGER")));

        assertEquals("review.no_permission", error.messageCode());
        verify(reviewTaskRepository, never()).updateStatusWithVersion(anyLong(), any(), any(), any(), anyInt());
        verify(skillVersionRepository, never()).save(any());
    }

    @Test
    void reviewerManagerSeesTaskForOversightWithoutApprovalFlag() {
        ReviewTask task = pendingTask(BASE_VERSION_ID);
        when(assignments.existsBySkillIdAndReviewerUserIdAndStatus(
                SKILL_ID, "manager", SkillReviewerAssignmentStatus.ACTIVE)).thenReturn(false);

        assertTrue(reviewService.canViewReview(task, "manager", namespace.getType(), Map.of(),
                Set.of("REVIEWER_MANAGER")));
        assertFalse(reviewService.canReview(task, "manager", namespace.getType(), Map.of(),
                Set.of("REVIEWER_MANAGER")));
    }

    @Test
    void revokedReviewerCannotApprovePendingTask() {
        ReviewTask task = pendingTask(BASE_VERSION_ID);
        when(reviewTaskRepository.findById(TASK_ID)).thenReturn(Optional.of(task));
        when(skillRepository.findLockedById(SKILL_ID)).thenReturn(Optional.empty());
        when(assignments.existsBySkillIdAndReviewerUserIdAndStatus(
                SKILL_ID, REVIEWER, SkillReviewerAssignmentStatus.ACTIVE)).thenReturn(false);

        assertThrows(DomainForbiddenException.class,
                () -> reviewService.approveReview(TASK_ID, REVIEWER, COMMENT, Map.of(), Set.of()));
        verify(reviewTaskRepository, never()).updateStatusWithVersion(anyLong(), any(), any(), any(), anyInt());
    }

    @Test
    void secondApprovalOfSettledTaskIsRejected() {
        SkillVersion proposed = pendingVersion(VERSION_ID, "1.1.0");
        ReviewTask task = pendingTask(BASE_VERSION_ID);
        when(assignments.existsBySkillIdAndReviewerUserIdAndStatus(
                SKILL_ID, REVIEWER, SkillReviewerAssignmentStatus.ACTIVE)).thenReturn(true);
        when(reviewTaskRepository.findById(TASK_ID)).thenReturn(Optional.of(task));
        when(skillRepository.findLockedById(SKILL_ID)).thenReturn(Optional.empty());
        when(namespaceRepository.findById(NAMESPACE_ID)).thenReturn(Optional.of(namespace));

        // The first decision marks the task APPROVED (as the optimistic update does).
        when(reviewTaskRepository.updateStatusWithVersion(eq(TASK_ID), eq(ReviewTaskStatus.APPROVED),
                eq(REVIEWER), any(), eq(1))).thenReturn(1);
        when(reviewTaskRepository.recordDecision(TASK_ID, ReviewDecisionMethod.HUMAN, null)).thenReturn(1);
        when(skillVersionRepository.findBySkillIdAndStatus(SKILL_ID, SkillVersionStatus.PUBLISHED))
                .thenReturn(List.of(baseVersion));
        when(skillVersionRepository.findById(VERSION_ID)).thenReturn(Optional.of(proposed));
        when(skillRepository.findById(SKILL_ID)).thenReturn(Optional.of(skill));
        when(skillRepository.findByNamespaceIdAndSlug(NAMESPACE_ID, "example-template")).thenReturn(List.of(skill));
        when(skillVersionRepository.save(any(SkillVersion.class))).thenAnswer(call -> call.getArgument(0));

        reviewService.approveReview(TASK_ID, REVIEWER, COMMENT, Map.of(), Set.of());

        assertEquals(ReviewTaskStatus.APPROVED, task.getStatus());
        DomainBadRequestException second = assertThrows(DomainBadRequestException.class,
                () -> reviewService.approveReview(TASK_ID, REVIEWER, COMMENT, Map.of(), Set.of()));
        assertEquals("review.not_pending", second.messageCode());
        verify(reviewTaskRepository).updateStatusWithVersion(
                eq(TASK_ID), eq(ReviewTaskStatus.APPROVED), eq(REVIEWER), any(), eq(1));
    }

    @Test
    void staleBaseConflictsInsteadOfOverwritingNewerPublishedVersion() {
        SkillVersion newer = publishedVersion(200L, "1.2.0");
        newer.setPublishedAt(Instant.parse("2026-05-30T10:00:00Z"));
        ReviewTask task = pendingTask(BASE_VERSION_ID);
        when(assignments.existsBySkillIdAndReviewerUserIdAndStatus(
                SKILL_ID, REVIEWER, SkillReviewerAssignmentStatus.ACTIVE)).thenReturn(true);
        when(reviewTaskRepository.findById(TASK_ID)).thenReturn(Optional.of(task));
        when(skillRepository.findLockedById(SKILL_ID)).thenReturn(Optional.empty());
        when(skillVersionRepository.findBySkillIdAndStatus(SKILL_ID, SkillVersionStatus.PUBLISHED))
                .thenReturn(List.of(baseVersion, newer));
        when(skillVersionRepository.findById(BASE_VERSION_ID)).thenReturn(Optional.of(baseVersion));
        when(skillVersionRepository.findById(200L)).thenReturn(Optional.of(newer));

        DomainConflictException error = assertThrows(DomainConflictException.class,
                () -> reviewService.approveReview(TASK_ID, REVIEWER, COMMENT, Map.of(), Set.of()));

        assertEquals("review.approve.staleBase", error.messageCode());
        assertEquals(BASE_VERSION_ID, skill.getLatestVersionId());
        verify(reviewTaskRepository, never()).updateStatusWithVersion(anyLong(), any(), any(), any(), anyInt());
        verify(skillVersionRepository, never()).save(any());
        verify(eventPublisher, never()).publishEvent(any(SkillPublishedEvent.class));
    }

    @Test
    void firstPublicationConflictsOnceAnotherVersionIsPublished() {
        SkillVersion first = pendingVersion(VERSION_ID, "1.0.0");
        ReviewTask task = new ReviewTask(VERSION_ID, SKILL_ID, NAMESPACE_ID, "1.0.0", SUBMITTER);
        setId(task, TASK_ID);
        task.captureOwnershipRevision(0);
        // base stays null: the proposal was a first publication
        when(assignments.existsBySkillIdAndReviewerUserIdAndStatus(
                SKILL_ID, REVIEWER, SkillReviewerAssignmentStatus.ACTIVE)).thenReturn(true);
        when(reviewTaskRepository.findById(TASK_ID)).thenReturn(Optional.of(task));
        when(skillRepository.findLockedById(SKILL_ID)).thenReturn(Optional.empty());
        when(skillVersionRepository.findBySkillIdAndStatus(SKILL_ID, SkillVersionStatus.PUBLISHED))
                .thenReturn(List.of(first));
        when(skillVersionRepository.findById(VERSION_ID)).thenReturn(Optional.of(first));

        DomainConflictException error = assertThrows(DomainConflictException.class,
                () -> reviewService.approveReview(TASK_ID, REVIEWER, COMMENT, Map.of(), Set.of()));

        assertEquals("review.approve.staleBase", error.messageCode());
        verify(reviewTaskRepository, never()).updateStatusWithVersion(anyLong(), any(), any(), any(), anyInt());
    }

    @Test
    void returnRequiresCommentAndLeavesPublishedReleaseAndLatestUnchanged() {
        ReviewTask task = pendingTask(BASE_VERSION_ID);
        when(assignments.existsBySkillIdAndReviewerUserIdAndStatus(
                SKILL_ID, REVIEWER, SkillReviewerAssignmentStatus.ACTIVE)).thenReturn(true);
        when(reviewTaskRepository.findById(TASK_ID)).thenReturn(Optional.of(task));
        when(skillRepository.findLockedById(SKILL_ID)).thenReturn(Optional.empty());

        DomainBadRequestException missing = assertThrows(DomainBadRequestException.class,
                () -> reviewService.rejectReview(TASK_ID, REVIEWER, "   ", Map.of(), Set.of()));
        assertEquals("review.reject.commentRequired", missing.messageCode());
        verify(reviewTaskRepository, never()).updateStatusWithVersion(anyLong(), any(), any(), any(), anyInt());

        SkillVersion proposed = pendingVersion(VERSION_ID, "1.1.0");
        when(reviewTaskRepository.updateStatusWithVersion(eq(TASK_ID), eq(ReviewTaskStatus.REJECTED),
                eq(REVIEWER), eq("Not ready yet"), eq(1))).thenReturn(1);
        when(skillVersionRepository.findById(VERSION_ID)).thenReturn(Optional.of(proposed));
        when(skillRepository.findById(SKILL_ID)).thenReturn(Optional.of(skill));
        when(skillVersionRepository.save(any(SkillVersion.class))).thenAnswer(call -> call.getArgument(0));

        reviewService.rejectReview(TASK_ID, REVIEWER, "Not ready yet", Map.of(), Set.of());

        assertEquals(ReviewTaskStatus.REJECTED, task.getStatus());
        assertEquals(SkillVersionStatus.REJECTED, proposed.getStatus());
        assertEquals(BASE_VERSION_ID, skill.getLatestVersionId());
        assertEquals(SkillVersionStatus.PUBLISHED, baseVersion.getStatus());
        verify(skillRepository, never()).save(any());
        verify(skillVersionRepository, never()).save(baseVersion);
        verify(eventPublisher, never()).publishEvent(any(SkillPublishedEvent.class));
    }

    @Test
    void submitReviewCapturesCurrentPublishedBaseVersion() {
        SkillVersion draft = new SkillVersion(SKILL_ID, "1.1.0", SUBMITTER);
        setId(draft, VERSION_ID);
        draft.setStatus(SkillVersionStatus.DRAFT);
        when(skillVersionRepository.findById(VERSION_ID)).thenReturn(Optional.of(draft));
        when(skillRepository.findById(SKILL_ID)).thenReturn(Optional.of(skill));
        when(skillVersionRepository.findBySkillIdAndStatus(SKILL_ID, SkillVersionStatus.PUBLISHED))
                .thenReturn(List.of(baseVersion));
        when(reviewTaskRepository.save(any(ReviewTask.class))).thenAnswer(call -> call.getArgument(0));
        var ownerAccess = mock(SkillOwnerAccessPolicy.class);
        when(ownerAccess.isResponsible(skill, SUBMITTER)).thenReturn(true);
        ReviewService service = new ReviewService(ownerAccess, reviewTaskRepository, skillVersionRepository,
                skillRepository, namespaceRepository, permissionChecker, eventPublisher, new ObjectMapper(),
                skillGovernanceService, governanceNotificationService, entityManager, CLOCK);
        service.setDesignatedReviewPolicy(policy);

        ReviewTask saved = service.submitReview(VERSION_ID, SUBMITTER, Map.of(), Set.of());

        assertEquals(BASE_VERSION_ID, saved.getBaseVersionId());
        assertEquals(SkillVersionStatus.PENDING_REVIEW, draft.getStatus());
        assertEquals(BASE_VERSION_ID, skill.getLatestVersionId());
    }

    @Test
    void automaticPublicationIsDisabledInDesignatedMode() {
        SkillVersion proposed = pendingVersion(VERSION_ID, "1.1.0");
        ReviewTask task = pendingTask(BASE_VERSION_ID);

        assertFalse(reviewService.approveAutomatically(task, skill, proposed, "scan-task-1"));

        verifyNoInteractions(reviewTaskRepository, eventPublisher);
        assertEquals(SkillVersionStatus.PENDING_REVIEW, proposed.getStatus());
        assertEquals(BASE_VERSION_ID, skill.getLatestVersionId());
    }

    @Test
    void assignedReviewerCanReadTaskWhileNonAssignedAdminCannotApprove() {
        ReviewTask task = pendingTask(BASE_VERSION_ID);
        when(assignments.existsBySkillIdAndReviewerUserIdAndStatus(
                SKILL_ID, REVIEWER, SkillReviewerAssignmentStatus.ACTIVE)).thenReturn(true);
        when(assignments.existsBySkillIdAndReviewerUserIdAndStatus(
                SKILL_ID, ADMIN, SkillReviewerAssignmentStatus.ACTIVE)).thenReturn(false);

        assertTrue(reviewService.canViewReview(task, REVIEWER, namespace.getType(), Map.of(), Set.of()));
        assertTrue(reviewService.canReview(task, REVIEWER, namespace.getType(), Map.of(), Set.of()));
        assertFalse(reviewService.canReview(task, ADMIN, namespace.getType(), Map.of(), Set.of("SUPER_ADMIN")));
        assertTrue(reviewService.canViewReview(task, SUBMITTER, namespace.getType(), Map.of(), Set.of()));
    }

    private void stubDecision(ReviewTask task, SkillVersion proposed, List<SkillVersion> published) {
        when(reviewTaskRepository.findById(TASK_ID)).thenReturn(Optional.of(task));
        when(skillRepository.findLockedById(SKILL_ID)).thenReturn(Optional.empty());
        when(reviewTaskRepository.updateStatusWithVersion(eq(TASK_ID), eq(ReviewTaskStatus.APPROVED),
                anyString(), any(), eq(1))).thenReturn(1);
        when(reviewTaskRepository.recordDecision(eq(TASK_ID), eq(ReviewDecisionMethod.HUMAN), isNull())).thenReturn(1);
        when(skillVersionRepository.findBySkillIdAndStatus(SKILL_ID, SkillVersionStatus.PUBLISHED))
                .thenReturn(published);
        when(skillVersionRepository.findById(VERSION_ID)).thenReturn(Optional.of(proposed));
        when(skillRepository.findById(SKILL_ID)).thenReturn(Optional.of(skill));
        when(skillRepository.findByNamespaceIdAndSlug(NAMESPACE_ID, "example-template")).thenReturn(List.of(skill));
    }

    private ReviewTask pendingTask(Long baseVersionId) {
        ReviewTask task = new ReviewTask(VERSION_ID, SKILL_ID, NAMESPACE_ID, "1.1.0", SUBMITTER);
        setId(task, TASK_ID);
        task.captureOwnershipRevision(0);
        task.captureBaseVersion(baseVersionId);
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
