package com.iflytek.skillhub.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.iflytek.skillhub.auth.rbac.RbacService;
import com.iflytek.skillhub.domain.audit.AuditLogService;
import com.iflytek.skillhub.domain.review.DesignatedReviewPolicy;
import com.iflytek.skillhub.domain.review.ReviewerRevokeAutopublishService;
import com.iflytek.skillhub.domain.review.SkillReviewerAssignment;
import com.iflytek.skillhub.domain.review.SkillReviewerAssignmentRepository;
import com.iflytek.skillhub.domain.shared.exception.DomainBadRequestException;
import com.iflytek.skillhub.domain.shared.exception.DomainForbiddenException;
import com.iflytek.skillhub.domain.shared.exception.DomainNotFoundException;
import com.iflytek.skillhub.domain.skill.Skill;
import com.iflytek.skillhub.domain.skill.SkillRepository;
import com.iflytek.skillhub.domain.user.UserAccount;
import com.iflytek.skillhub.domain.user.UserAccountRepository;
import com.iflytek.skillhub.dto.ReviewerAssignmentsResponse;
import com.iflytek.skillhub.observability.RequestIdAccessor;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class ReviewerAssignmentAppServiceTest {

    private static final Long SKILL_ID = 30L;
    private static final String ADMIN = "admin";
    private static final String REVIEWER = "reviewer";
    private static final Instant NOW = Instant.parse("2026-06-01T10:00:00Z");

    private final DesignatedReviewPolicy policy = mock(DesignatedReviewPolicy.class);
    private final SkillRepository skills = mock(SkillRepository.class);
    private final UserAccountRepository accounts = mock(UserAccountRepository.class);
    private final RbacService rbac = mock(RbacService.class);
    private final AuditLogService audit = mock(AuditLogService.class);
    private final RequestIdAccessor requestIds = mock(RequestIdAccessor.class);
    private final ReviewerRevokeAutopublishService revokeAutopublish = mock(ReviewerRevokeAutopublishService.class);
    private final ReviewerAssignmentAppService service = new ReviewerAssignmentAppService(
            policy, skills, accounts, rbac, audit, requestIds, Clock.fixed(NOW, ZoneOffset.UTC), revokeAutopublish);

    @BeforeEach
    void defaults() {
        org.mockito.Mockito.lenient().when(skills.findById(SKILL_ID)).thenReturn(Optional.of(mock(Skill.class)));
        org.mockito.Mockito.lenient().when(skills.findLockedById(SKILL_ID)).thenReturn(Optional.of(mock(Skill.class)));
        org.mockito.Mockito.lenient().when(rbac.getUserRoleCodes(ADMIN)).thenReturn(Set.of("SUPER_ADMIN"));
        org.mockito.Mockito.lenient().when(rbac.getUserRoleCodes("skill-admin")).thenReturn(Set.of("SKILL_ADMIN"));
        org.mockito.Mockito.lenient().when(rbac.getUserRoleCodes("user")).thenReturn(Set.of("USER"));
        org.mockito.Mockito.lenient().when(policy.activeReviewers(SKILL_ID)).thenReturn(List.of());
        org.mockito.Mockito.lenient().when(requestIds.current()).thenReturn("request-1");
    }

    @Test
    void nonAdminCannotListAssignOrRevoke() {
        org.mockito.Mockito.doThrow(new DomainForbiddenException("review.reviewer.adminOnly"))
                .when(policy).assertCanManageReviewers(Set.of("SKILL_ADMIN"));

        assertThrows(DomainForbiddenException.class, () -> service.list(SKILL_ID, "skill-admin"));
        assertThrows(DomainForbiddenException.class, () -> service.assign(SKILL_ID, REVIEWER,
                "skill-admin", new AuditRequestContext("127.0.0.1", "test")));
        assertThrows(DomainForbiddenException.class, () -> service.revoke(SKILL_ID, REVIEWER,
                "skill-admin", new AuditRequestContext("127.0.0.1", "test")));
        verifyNoInteractions(accounts, audit);
        verify(policy, never()).assign(any(), anyString(), anyString(), any());
        verify(policy, never()).revoke(any(), anyString(), anyString(), any());
    }

    @Test
    void reviewerManagerListsAssignsAndRevokesWithRealPolicy() {
        SkillReviewerAssignmentRepository assignmentRepository =
                mock(SkillReviewerAssignmentRepository.class);
        when(assignmentRepository.save(any(SkillReviewerAssignment.class)))
                .thenAnswer(call -> {
                    SkillReviewerAssignment assignment = call.getArgument(0);
                    if (assignment.getId() == null) {
                        setId(assignment, 56L);
                    }
                    return assignment;
                });
        DesignatedReviewPolicy realPolicy = new DesignatedReviewPolicy(
                assignmentRepository,
                mock(com.iflytek.skillhub.domain.skill.SkillVersionRepository.class),
                skills, true);
        ReviewerAssignmentAppService managerService = new ReviewerAssignmentAppService(
                realPolicy, skills, accounts, rbac, audit, requestIds, Clock.fixed(NOW, ZoneOffset.UTC),
                revokeAutopublish);
        when(rbac.getUserRoleCodes("manager")).thenReturn(Set.of("REVIEWER_MANAGER"));
        UserAccount account = new UserAccount(REVIEWER, "Reviewer One", "reviewer@example.invalid", null);
        when(accounts.findById(REVIEWER)).thenReturn(Optional.of(account));
        SkillReviewerAssignment saved = new SkillReviewerAssignment(SKILL_ID, REVIEWER, "manager", NOW);
        setId(saved, 56L);
        when(accounts.findByIdIn(List.of(REVIEWER))).thenReturn(List.of(account));
        when(assignmentRepository.findBySkillIdAndReviewerUserId(SKILL_ID, REVIEWER))
                .thenReturn(Optional.empty(), Optional.of(saved));
        when(assignmentRepository.findBySkillIdAndStatusOrderByAssignedAtAscIdAsc(
                SKILL_ID, com.iflytek.skillhub.domain.review.SkillReviewerAssignmentStatus.ACTIVE))
                .thenReturn(List.of(), List.of(saved), List.of());

        assertEquals(List.of(), managerService.list(SKILL_ID, "manager").reviewers());
        ReviewerAssignmentsResponse assigned = managerService.assign(SKILL_ID, REVIEWER, "manager",
                new AuditRequestContext("127.0.0.1", "test"));
        assertEquals(REVIEWER, assigned.reviewers().getFirst().userId());
        ReviewerAssignmentsResponse revoked = managerService.revoke(SKILL_ID, REVIEWER, "manager",
                new AuditRequestContext("127.0.0.1", "test"));
        assertEquals(List.of(), revoked.reviewers());
        verify(audit).record(eq("manager"), eq("REVIEWER_ASSIGNED"), eq("SKILL_REVIEWER_ASSIGNMENT"), eq(56L),
                eq("request-1"), eq("127.0.0.1"), eq("test"), anyString());
        verify(audit).record(eq("manager"), eq("REVIEWER_REVOKED"), eq("SKILL_REVIEWER_ASSIGNMENT"), eq(SKILL_ID),
                eq("request-1"), eq("127.0.0.1"), eq("test"), anyString());
    }

    @Test
    void adminAssignsReviewerAndAuditIsRecorded() {
        UserAccount account = new UserAccount(REVIEWER, "Reviewer One", "reviewer@example.invalid", null);
        when(accounts.findById(REVIEWER)).thenReturn(Optional.of(account));
        SkillReviewerAssignment saved = new SkillReviewerAssignment(SKILL_ID, REVIEWER, ADMIN, NOW);
        setId(saved, 55L);
        when(policy.assign(SKILL_ID, REVIEWER, ADMIN, NOW)).thenReturn(saved);
        when(policy.activeReviewers(SKILL_ID)).thenReturn(List.of(saved));
        when(accounts.findByIdIn(List.of(REVIEWER))).thenReturn(List.of(account));

        ReviewerAssignmentsResponse response = service.assign(SKILL_ID, " reviewer ", ADMIN,
                new AuditRequestContext("127.0.0.1", "test-agent"));

        assertEquals(SKILL_ID, response.skillId());
        assertEquals(1, response.reviewers().size());
        assertEquals(REVIEWER, response.reviewers().getFirst().userId());
        assertEquals("Reviewer One", response.reviewers().getFirst().displayName());
        assertEquals(ADMIN, response.reviewers().getFirst().assignedBy());
        assertEquals(NOW, response.reviewers().getFirst().assignedAt());
        ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
        verify(audit).record(eq(ADMIN), eq("REVIEWER_ASSIGNED"), eq("SKILL_REVIEWER_ASSIGNMENT"), eq(55L),
                eq("request-1"), eq("127.0.0.1"), eq("test-agent"), detail.capture());
        assertTrue(detail.getValue().contains(REVIEWER));
        assertTrue(detail.getValue().contains("\"skillId\":30"));
    }

    @Test
    void assignRejectsUnknownUserInvalidUserIdAndUnknownSkill() {
        when(accounts.findById("ghost")).thenReturn(Optional.empty());
        assertThrows(DomainNotFoundException.class,
                () -> service.assign(SKILL_ID, "ghost", ADMIN, null));
        assertThrows(DomainBadRequestException.class,
                () -> service.assign(SKILL_ID, "   ", ADMIN, null));
        assertThrows(DomainBadRequestException.class,
                () -> service.assign(SKILL_ID, "x".repeat(129), ADMIN, null));

        when(skills.findById(999L)).thenReturn(Optional.empty());
        assertThrows(DomainNotFoundException.class, () -> service.list(999L, ADMIN));
        verify(policy, never()).assign(any(), anyString(), anyString(), any());
    }

    @Test
    void adminRevokesReviewerAndAuditIsRecorded() {
        when(policy.revoke(SKILL_ID, REVIEWER, ADMIN, NOW)).thenReturn(true);

        ReviewerAssignmentsResponse response = service.revoke(SKILL_ID, REVIEWER, ADMIN,
                new AuditRequestContext("127.0.0.1", "test-agent"));

        assertEquals(List.of(), response.reviewers());
        verify(audit).record(eq(ADMIN), eq("REVIEWER_REVOKED"), eq("SKILL_REVIEWER_ASSIGNMENT"), eq(SKILL_ID),
                eq("request-1"), eq("127.0.0.1"), eq("test-agent"), anyString());
        // The revoke-triggered system publication runs in the same transaction while the Skill is locked.
        verify(skills).findLockedById(SKILL_ID);
        verify(revokeAutopublish).afterRevoke(SKILL_ID, REVIEWER, "request-1", "127.0.0.1", "test-agent");
    }

    @Test
    void revokeOfNonAssignedReviewerFailsClosed() {
        when(policy.revoke(SKILL_ID, REVIEWER, ADMIN, NOW)).thenReturn(false);

        assertThrows(DomainNotFoundException.class,
                () -> service.revoke(SKILL_ID, REVIEWER, ADMIN, null));
        verify(audit, never()).record(any(), anyString(), anyString(), any(), any(), any(), any(), any());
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
