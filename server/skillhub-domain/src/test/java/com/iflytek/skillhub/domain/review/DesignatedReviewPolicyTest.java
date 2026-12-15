package com.iflytek.skillhub.domain.review;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.iflytek.skillhub.domain.shared.exception.DomainConflictException;
import com.iflytek.skillhub.domain.shared.exception.DomainForbiddenException;
import com.iflytek.skillhub.domain.skill.Skill;
import com.iflytek.skillhub.domain.skill.SkillRepository;
import com.iflytek.skillhub.domain.skill.SkillVersion;
import com.iflytek.skillhub.domain.skill.SkillVersionRepository;
import com.iflytek.skillhub.domain.skill.SkillVersionStatus;
import com.iflytek.skillhub.domain.skill.SkillVisibility;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class DesignatedReviewPolicyTest {

    private static final Long SKILL_ID = 30L;
    private static final String ADMIN = "admin";
    private static final String REVIEWER = "reviewer";
    private static final Instant NOW = Instant.parse("2026-06-01T10:00:00Z");

    private final SkillReviewerAssignmentRepository assignments = mock(SkillReviewerAssignmentRepository.class);
    private final SkillVersionRepository versions = mock(SkillVersionRepository.class);
    private final SkillRepository skills = mock(SkillRepository.class);
    private final DesignatedReviewPolicy policy = new DesignatedReviewPolicy(assignments, versions, skills, true);

    @BeforeEach
    void defaults() {
        org.mockito.Mockito.lenient().when(assignments.save(any(SkillReviewerAssignment.class)))
                .thenAnswer(call -> call.getArgument(0));
    }

    @Test
    void onlyPlatformAdminMayManageReviewers() {
        assertTrue(policy.isAdmin(Set.of("SUPER_ADMIN")));
        assertFalse(policy.isAdmin(Set.of("SKILL_ADMIN")));
        assertFalse(policy.isAdmin(Set.of()));
        assertTrue(policy.isOversight(Set.of("SKILL_ADMIN")));
        assertTrue(policy.isOversight(Set.of("SUPER_ADMIN")));

        DomainForbiddenException denied = assertThrows(DomainForbiddenException.class,
                () -> policy.assertCanManageReviewers(Set.of("SKILL_ADMIN")));
        assertEquals("review.reviewer.adminOnly", denied.messageCode());
        policy.assertCanManageReviewers(Set.of("SUPER_ADMIN"));
    }

    @Test
    void reviewerManagerMayManageReviewersAndGetsOversightButNotApproval() {
        assertTrue(policy.isReviewerManager(Set.of("REVIEWER_MANAGER")));
        assertFalse(policy.isReviewerManager(Set.of("SUPER_ADMIN")));
        assertFalse(policy.isAdmin(Set.of("REVIEWER_MANAGER")));
        assertTrue(policy.isOversight(Set.of("REVIEWER_MANAGER")));

        policy.assertCanManageReviewers(Set.of("REVIEWER_MANAGER"));
        policy.assertCanManageReviewers(Set.of("SUPER_ADMIN"));

        DomainForbiddenException denied = assertThrows(DomainForbiddenException.class,
                () -> policy.assertCanManageReviewers(Set.of("SKILL_ADMIN")));
        assertEquals("review.reviewer.adminOnly", denied.messageCode());
    }

    @Test
    void assignCreatesActiveReviewerAndIsIdempotent() {
        when(assignments.findBySkillIdAndReviewerUserId(SKILL_ID, REVIEWER)).thenReturn(Optional.empty());

        SkillReviewerAssignment created = policy.assign(SKILL_ID, " reviewer ", ADMIN, NOW);

        assertEquals(SKILL_ID, created.getSkillId());
        assertEquals(REVIEWER, created.getReviewerUserId());
        assertEquals(ADMIN, created.getAssignedBy());
        assertEquals(NOW, created.getAssignedAt());
        assertTrue(created.isActive());
        verify(assignments).save(any(SkillReviewerAssignment.class));
        org.mockito.Mockito.clearInvocations(assignments);

        when(assignments.findBySkillIdAndReviewerUserId(SKILL_ID, REVIEWER)).thenReturn(Optional.of(created));
        SkillReviewerAssignment again = policy.assign(SKILL_ID, REVIEWER, "another-admin", NOW.plusSeconds(5));
        assertEquals(created, again);
        assertEquals(ADMIN, again.getAssignedBy());
        verify(assignments, never()).save(any(SkillReviewerAssignment.class));
    }

    @Test
    void revokeDeactivatesReviewerAndReassignRestoresTheSameRow() {
        SkillReviewerAssignment assignment = new SkillReviewerAssignment(SKILL_ID, REVIEWER, ADMIN, NOW);
        when(assignments.findBySkillIdAndReviewerUserId(SKILL_ID, REVIEWER)).thenReturn(Optional.of(assignment));

        assertTrue(policy.revoke(SKILL_ID, REVIEWER, ADMIN, NOW.plusSeconds(60)));
        assertFalse(assignment.isActive());
        assertEquals(SkillReviewerAssignmentStatus.REVOKED, assignment.getStatus());
        assertEquals(ADMIN, assignment.getRevokedBy());
        assertEquals(NOW.plusSeconds(60), assignment.getRevokedAt());

        // A second revoke finds no active row and is a no-op.
        assertFalse(policy.revoke(SKILL_ID, REVIEWER, ADMIN, NOW.plusSeconds(120)));

        SkillReviewerAssignment restored = policy.assign(SKILL_ID, REVIEWER, "other-admin", NOW.plusSeconds(180));
        assertTrue(restored.isActive());
        assertEquals("other-admin", restored.getAssignedBy());
        assertEquals(NOW.plusSeconds(180), restored.getAssignedAt());
        assertNull(restored.getRevokedAt());
        assertEquals(NOW, restored.getCreatedAt());
    }

    @Test
    void assignmentListIsReadLiveSoAChangeBeforeApprovalApplies() {
        when(assignments.existsBySkillIdAndReviewerUserIdAndStatus(
                SKILL_ID, REVIEWER, SkillReviewerAssignmentStatus.ACTIVE)).thenReturn(true, false);

        assertTrue(policy.isAssignedReviewer(SKILL_ID, REVIEWER));
        assertFalse(policy.isAssignedReviewer(SKILL_ID, REVIEWER));
        assertFalse(policy.isAssignedReviewer(SKILL_ID, "someone-else"));
        assertFalse(policy.isAssignedReviewer(null, REVIEWER));
    }

    @Test
    void assignmentIsScopedToItsTemplate() {
        when(assignments.existsBySkillIdAndReviewerUserIdAndStatus(
                SKILL_ID, REVIEWER, SkillReviewerAssignmentStatus.ACTIVE)).thenReturn(true);
        when(assignments.existsBySkillIdAndReviewerUserIdAndStatus(
                99L, REVIEWER, SkillReviewerAssignmentStatus.ACTIVE)).thenReturn(false);

        assertTrue(policy.isAssignedReviewer(SKILL_ID, REVIEWER));
        assertFalse(policy.isAssignedReviewer(99L, REVIEWER));
    }

    @Test
    void latestPublishedVersionWinsByPublishTime() {
        SkillVersion older = published(11L, "1.0.0", Instant.parse("2026-05-01T10:00:00Z"));
        SkillVersion newer = published(12L, "1.1.0", Instant.parse("2026-05-02T10:00:00Z"));
        when(versions.findBySkillIdAndStatus(SKILL_ID, SkillVersionStatus.PUBLISHED))
                .thenReturn(List.of(older, newer));

        assertEquals(12L, policy.latestPublishedVersionId(SKILL_ID));
        when(versions.findBySkillIdAndStatus(SKILL_ID, SkillVersionStatus.PUBLISHED)).thenReturn(List.of());
        assertNull(policy.latestPublishedVersionId(SKILL_ID));
    }

    @Test
    void baseVersionMustStillBeTheLatestPublishedVersion() {
        SkillVersion base = published(11L, "1.0.0", Instant.parse("2026-05-01T10:00:00Z"));
        SkillVersion newer = published(12L, "1.1.0", Instant.parse("2026-05-02T10:00:00Z"));
        when(versions.findById(11L)).thenReturn(Optional.of(base));
        when(versions.findById(12L)).thenReturn(Optional.of(newer));

        ReviewTask current = task(11L);
        when(versions.findBySkillIdAndStatus(SKILL_ID, SkillVersionStatus.PUBLISHED)).thenReturn(List.of(base));
        policy.assertBaseVersionCurrent(current);

        when(versions.findBySkillIdAndStatus(SKILL_ID, SkillVersionStatus.PUBLISHED))
                .thenReturn(List.of(base, newer));
        DomainConflictException stale = assertThrows(DomainConflictException.class,
                () -> policy.assertBaseVersionCurrent(current));
        assertEquals("review.approve.staleBase", stale.messageCode());

        // A first publication (no base) passes only while nothing is published yet.
        ReviewTask first = task(null);
        when(versions.findBySkillIdAndStatus(SKILL_ID, SkillVersionStatus.PUBLISHED)).thenReturn(List.of());
        policy.assertBaseVersionCurrent(first);
        when(versions.findBySkillIdAndStatus(SKILL_ID, SkillVersionStatus.PUBLISHED)).thenReturn(List.of(base));
        assertThrows(DomainConflictException.class, () -> policy.assertBaseVersionCurrent(first));
    }

    @Test
    void nonVersionReviewSubjectsAreNotSubjectToBaseCheck() {
        ReviewTask suite = ReviewTask.forSuiteVersion(1L, 2L, 3L, "1.0.0", "author");
        policy.assertBaseVersionCurrent(suite);
        verify(versions, never()).findBySkillIdAndStatus(any(), any());
    }

    @Test
    void assignedNamespacesComeFromTheReviewersTemplates() {
        Skill first = skill(1L, 7L);
        Skill second = skill(2L, 8L);
        when(assignments.findActiveSkillIdsByReviewerUserId(REVIEWER)).thenReturn(List.of(1L, 2L, 3L));
        when(skills.findById(1L)).thenReturn(Optional.of(first));
        when(skills.findById(2L)).thenReturn(Optional.of(second));
        when(skills.findById(3L)).thenReturn(Optional.empty());

        assertEquals(List.of(7L, 8L), policy.assignedNamespaceIds(REVIEWER));
        assertEquals(List.of(), policy.assignedNamespaceIds(" "));
    }

    @Test
    void entityRejectsBlankUserIds() {
        assertThrows(IllegalArgumentException.class,
                () -> new SkillReviewerAssignment(SKILL_ID, " ", ADMIN, NOW));
        assertThrows(IllegalArgumentException.class,
                () -> new SkillReviewerAssignment(SKILL_ID, REVIEWER, null, NOW));
        SkillReviewerAssignment assignment = new SkillReviewerAssignment(SKILL_ID, REVIEWER, ADMIN, NOW);
        assertNotNull(assignment.getCreatedAt());
        assertEquals(SkillReviewerAssignmentStatus.ACTIVE, assignment.getStatus());
    }

    private ReviewTask task(Long baseVersionId) {
        ReviewTask task = new ReviewTask(101L, SKILL_ID, 20L, "1.1.0", "author");
        task.captureBaseVersion(baseVersionId);
        return task;
    }

    private SkillVersion published(Long id, String version, Instant publishedAt) {
        SkillVersion value = new SkillVersion(SKILL_ID, version, "owner");
        setId(value, id);
        value.setStatus(SkillVersionStatus.PUBLISHED);
        value.setPublishedAt(publishedAt);
        return value;
    }

    private Skill skill(Long id, Long namespaceId) {
        Skill value = new Skill(namespaceId, "template-" + id, "owner", SkillVisibility.PUBLIC);
        setId(value, id);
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
