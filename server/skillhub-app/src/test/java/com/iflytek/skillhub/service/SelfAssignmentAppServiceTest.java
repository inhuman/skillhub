package com.iflytek.skillhub.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.iflytek.skillhub.domain.audit.AuditLogService;
import com.iflytek.skillhub.domain.namespace.Namespace;
import com.iflytek.skillhub.domain.namespace.NamespaceAccessService;
import com.iflytek.skillhub.domain.namespace.NamespaceRepository;
import com.iflytek.skillhub.domain.namespace.NamespaceType;
import com.iflytek.skillhub.domain.review.DesignatedReviewPolicy;
import com.iflytek.skillhub.domain.review.ReviewerRevokeAutopublishService;
import com.iflytek.skillhub.domain.review.SkillReviewerAssignment;
import com.iflytek.skillhub.domain.shared.exception.DomainForbiddenException;
import com.iflytek.skillhub.domain.shared.exception.DomainNotFoundException;
import com.iflytek.skillhub.domain.skill.Skill;
import com.iflytek.skillhub.domain.skill.SkillOwnerAccessPolicy;
import com.iflytek.skillhub.domain.skill.SkillRepository;
import com.iflytek.skillhub.domain.skill.SkillVisibility;
import com.iflytek.skillhub.domain.skill.conversion.SkillOwnershipConversionService;
import com.iflytek.skillhub.domain.user.UserAccount;
import com.iflytek.skillhub.domain.user.UserAccountRepository;
import com.iflytek.skillhub.dto.ReviewerAssignmentsResponse;
import com.iflytek.skillhub.observability.RequestIdAccessor;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

/**
 * Responsible-user self-assignment: only the Skill's responsible user may assign or revoke their
 * own reviewer seat, never another user. Reviewer managers and platform administrators keep using
 * the admin endpoints, so the self-service route grants no extra authority.
 */
class SelfAssignmentAppServiceTest {

    private static final Long SKILL_ID = 30L;
    private static final Long NAMESPACE_ID = 20L;
    private static final String OWNER = "owner-1";
    private static final String OTHER = "other-1";
    private static final Instant NOW = Instant.parse("2026-06-01T10:00:00Z");

    private final DesignatedReviewPolicy policy = mock(DesignatedReviewPolicy.class);
    private final SkillRepository skills = mock(SkillRepository.class);
    private final NamespaceRepository namespaces = mock(NamespaceRepository.class);
    private final NamespaceAccessService namespaceAccess = mock(NamespaceAccessService.class);
    private final ObjectProvider<SkillOwnershipConversionService> conversionRestriction = mock(ObjectProvider.class);
    private final UserAccountRepository accounts = mock(UserAccountRepository.class);
    private final AuditLogService audit = mock(AuditLogService.class);
    private final RequestIdAccessor requestIds = mock(RequestIdAccessor.class);
    private final ReviewerRevokeAutopublishService revokeAutopublish = mock(ReviewerRevokeAutopublishService.class);

    private final SkillOwnerAccessPolicy ownerAccess =
            new SkillOwnerAccessPolicy(namespaces, namespaceAccess);

    private final SelfAssignmentAppService service = new SelfAssignmentAppService(
            policy, skills, ownerAccess, conversionRestriction, accounts, audit, requestIds,
            Clock.fixed(NOW, ZoneOffset.UTC), revokeAutopublish);

    private Skill skill;
    private Namespace namespace;

    @BeforeEach
    void defaults() {
        skill = new Skill(NAMESPACE_ID, "example-template", OWNER, SkillVisibility.PUBLIC);
        setId(skill, SKILL_ID);
        namespace = new Namespace("team-a", "Team A", "admin");
        namespace.setType(NamespaceType.GLOBAL);

        lenient().when(skills.findLockedById(SKILL_ID)).thenReturn(Optional.of(skill));
        lenient().when(skills.findById(SKILL_ID)).thenReturn(Optional.of(skill));
        lenient().when(namespaces.findById(NAMESPACE_ID)).thenReturn(Optional.of(namespace));
        lenient().when(namespaceAccess.isMember(NAMESPACE_ID, OWNER)).thenReturn(true);
        lenient().when(conversionRestriction.getIfAvailable()).thenReturn(null);
        lenient().when(requestIds.current()).thenReturn("request-1");
        lenient().when(policy.activeReviewers(SKILL_ID)).thenReturn(List.of());
    }

    @Test
    void responsibleOwnerAssignsSelfAndAuditIsRecorded() {
        SkillReviewerAssignment saved = new SkillReviewerAssignment(SKILL_ID, OWNER, OWNER, NOW);
        setId(saved, 56L);
        when(policy.assign(SKILL_ID, OWNER, OWNER, NOW)).thenReturn(saved);
        when(policy.activeReviewers(SKILL_ID)).thenReturn(List.of(saved));
        when(accounts.findByIdIn(List.of(OWNER)))
                .thenReturn(List.of(new UserAccount(OWNER, "Owner One", "owner@example.invalid", null)));

        ReviewerAssignmentsResponse response = service.assignSelf(SKILL_ID, null, OWNER,
                new AuditRequestContext("127.0.0.1", "test-agent"));

        assertEquals(SKILL_ID, response.skillId());
        assertEquals(1, response.reviewers().size());
        assertEquals(OWNER, response.reviewers().getFirst().userId());
        assertEquals(OWNER, response.reviewers().getFirst().assignedBy());
        assertEquals("Owner One", response.reviewers().getFirst().displayName());

        verify(policy).assign(SKILL_ID, OWNER, OWNER, NOW);
        ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
        // Self-assign records the assignment row id, exactly like the admin assign route.
        verify(audit).record(eq(OWNER), eq("REVIEWER_ASSIGNED"), eq("SKILL_REVIEWER_ASSIGNMENT"),
                eq(56L), eq("request-1"), eq("127.0.0.1"), eq("test-agent"), detail.capture());
        assertTrue(detail.getValue().contains("\"self\":true"));
        assertTrue(detail.getValue().contains("\"reviewerUserId\":\"owner-1\""));
    }

    @Test
    void listSelfSeatReportsTheCallersActiveSeatForHydration() {
        SkillReviewerAssignment current = new SkillReviewerAssignment(SKILL_ID, OWNER, OWNER, NOW);
        setId(current, 71L);
        when(policy.activeReviewers(SKILL_ID)).thenReturn(List.of(current));
        when(accounts.findByIdIn(List.of(OWNER)))
                .thenReturn(List.of(new UserAccount(OWNER, "Owner One", "owner@example.invalid", null)));

        ReviewerAssignmentsResponse response = service.listSelfSeat(SKILL_ID, OWNER);

        assertEquals(SKILL_ID, response.skillId());
        assertEquals(List.of(OWNER), response.reviewers().stream()
                .map(ReviewerAssignmentsResponse.ReviewerAssignmentItem::userId).toList());
        verify(policy, never()).assign(any(), anyString(), anyString(), any());
        verify(policy, never()).revoke(any(), anyString(), anyString(), any());
        verifyNoInteractions(audit);
    }

    @Test
    void listSelfSeatNeverLeaksAnotherReviewerSeat() {
        SkillReviewerAssignment other = new SkillReviewerAssignment(SKILL_ID, OTHER, OWNER, NOW);
        SkillReviewerAssignment own = new SkillReviewerAssignment(SKILL_ID, OWNER, OTHER, NOW);
        when(policy.activeReviewers(SKILL_ID)).thenReturn(List.of(other, own));
        when(accounts.findByIdIn(List.of(OWNER)))
                .thenReturn(List.of(new UserAccount(OWNER, "Owner One", "owner@example.invalid", null)));

        ReviewerAssignmentsResponse response = service.listSelfSeat(SKILL_ID, OWNER);

        assertEquals(1, response.reviewers().size());
        assertEquals(OWNER, response.reviewers().getFirst().userId());
    }

    @Test
    void listSelfSeatReadsWithoutAPessimisticRowLock() {
        service.listSelfSeat(SKILL_ID, OWNER);

        // The read runs inside a readOnly transaction: a PESSIMISTIC_WRITE query here
        // is the live Skill-page 500 (SQLSTATE 25006). It must resolve through findById.
        verify(skills).findById(SKILL_ID);
        verify(skills, never()).findLockedById(SKILL_ID);
    }

    @Test
    void assignSelfKeepsThePessimisticRowLock() {
        service.assignSelf(SKILL_ID, null, OWNER, null);

        // The write path serializes with concurrent assign/revoke/publish on the row lock.
        verify(skills).findLockedById(SKILL_ID);
        verify(policy).assign(SKILL_ID, OWNER, OWNER, NOW);
    }

    @Test
    void revokeSelfKeepsThePessimisticRowLock() {
        when(policy.revoke(SKILL_ID, OWNER, OWNER, NOW)).thenReturn(true);

        service.revokeSelf(SKILL_ID, null, OWNER, null);

        verify(skills).findLockedById(SKILL_ID);
        verify(policy).revoke(SKILL_ID, OWNER, OWNER, NOW);
    }

    @Test
    void listSelfSeatDeniesNonResponsibleUsersLikeTheMutations() {
        DomainForbiddenException error = assertThrows(DomainForbiddenException.class,
                () -> service.listSelfSeat(SKILL_ID, OTHER));

        assertEquals("error.skill.access.denied", error.messageCode());
        verifyNoInteractions(audit);
    }

    @Test
    void namingOwnUserIdExplicitlyIsAcceptedAsSelf() {
        service.assignSelf(SKILL_ID, OWNER, OWNER, null);

        verify(policy).assign(SKILL_ID, OWNER, OWNER, NOW);
    }

    @Test
    void selfAssignFallsBackToTheSkillIdWhenTheAssignmentRowHasNoIdYet() {
        when(policy.assign(SKILL_ID, OWNER, OWNER, NOW))
                .thenReturn(new SkillReviewerAssignment(SKILL_ID, OWNER, OWNER, NOW));

        service.assignSelf(SKILL_ID, null, OWNER, null);

        verify(audit).record(eq(OWNER), eq("REVIEWER_ASSIGNED"), eq("SKILL_REVIEWER_ASSIGNMENT"),
                eq(SKILL_ID), any(), any(), any(), anyString());
    }

    @Test
    void nonOwnerIsDeniedWith403AndNeverReachesThePolicy() {
        DomainForbiddenException error = assertThrows(DomainForbiddenException.class,
                () -> service.assignSelf(SKILL_ID, null, OTHER, null));

        assertEquals("error.skill.access.denied", error.messageCode());
        verify(policy, never()).assign(any(), anyString(), anyString(), any());
        verifyNoInteractions(audit);
    }

    @Test
    void ownerCannotAssignAnotherUserThroughSelfService() {
        DomainForbiddenException error = assertThrows(DomainForbiddenException.class,
                () -> service.assignSelf(SKILL_ID, OTHER, OWNER, null));

        assertEquals("review.selfAssignment.selfOnly", error.messageCode());
        verify(policy, never()).assign(any(), anyString(), anyString(), any());
        verifyNoInteractions(audit);
    }

    @Test
    void ownerCannotRevokeAnotherUserThroughSelfService() {
        DomainForbiddenException error = assertThrows(DomainForbiddenException.class,
                () -> service.revokeSelf(SKILL_ID, OTHER, OWNER, null));

        assertEquals("review.selfAssignment.selfOnly", error.messageCode());
        verify(policy, never()).revoke(any(), anyString(), anyString(), any());
        verifyNoInteractions(audit, revokeAutopublish);
    }

    @Test
    void namespaceMaintainerIsResponsibleAndMayAssignSelf() {
        Skill owned = Skill.namespaceOwned(NAMESPACE_ID, "team-template", SkillVisibility.PUBLIC);
        setId(owned, 31L);
        owned.assignMaintainer("maintainer-1");
        when(skills.findLockedById(31L)).thenReturn(Optional.of(owned));
        when(namespaceAccess.isMember(NAMESPACE_ID, "maintainer-1")).thenReturn(true);

        service.assignSelf(31L, null, "maintainer-1", null);

        verify(policy).assign(31L, "maintainer-1", "maintainer-1", NOW);
    }

    @Test
    void ownerWhoLeftTheTeamNamespaceIsDenied() {
        namespace.setType(NamespaceType.TEAM);
        when(namespaceAccess.isMember(NAMESPACE_ID, OWNER)).thenReturn(false);

        DomainForbiddenException error = assertThrows(DomainForbiddenException.class,
                () -> service.assignSelf(SKILL_ID, null, OWNER, null));

        assertEquals("error.skill.access.denied", error.messageCode());
        verify(policy, never()).assign(any(), anyString(), anyString(), any());
    }

    @Test
    void pendingOwnershipConversionRestrictionKeepsTheOwnerOut() {
        SkillOwnershipConversionService conversion = mock(SkillOwnershipConversionService.class);
        when(conversionRestriction.getIfAvailable()).thenReturn(conversion);
        when(conversion.isRestricted(skill, OWNER)).thenReturn(true);

        DomainForbiddenException error = assertThrows(DomainForbiddenException.class,
                () -> service.assignSelf(SKILL_ID, null, OWNER, null));

        assertEquals("error.skill.access.denied", error.messageCode());
        verify(policy, never()).assign(any(), anyString(), anyString(), any());
    }

    @Test
    void platformAdminWhoIsNotTheOwnerCannotUseTheSelfRoute() {
        DomainForbiddenException error = assertThrows(DomainForbiddenException.class,
                () -> service.assignSelf(SKILL_ID, null, "super-admin", null));

        assertEquals("error.skill.access.denied", error.messageCode());
        verify(policy, never()).assign(any(), anyString(), anyString(), any());
    }

    @Test
    void missingSkillIsReportedAsNotFound() {
        when(skills.findLockedById(SKILL_ID)).thenReturn(Optional.empty());

        DomainNotFoundException error = assertThrows(DomainNotFoundException.class,
                () -> service.assignSelf(SKILL_ID, null, OWNER, null));

        assertEquals("error.skill.notFound", error.messageCode());
    }

    @Test
    void blankActorIsRefused() {
        DomainForbiddenException error = assertThrows(DomainForbiddenException.class,
                () -> service.assignSelf(SKILL_ID, null, "  ", null));

        assertEquals("error.auth.required", error.messageCode());
        verifyNoInteractions(skills);
    }

    @Test
    void selfRevokeRemovesTheSeatAndRunsTheRevokeTriggeredSystemPath() {
        when(policy.revoke(SKILL_ID, OWNER, OWNER, NOW)).thenReturn(true);

        ReviewerAssignmentsResponse response = service.revokeSelf(SKILL_ID, null, OWNER,
                new AuditRequestContext("127.0.0.1", "test-agent"));

        assertEquals(List.of(), response.reviewers());
        verify(policy).revoke(SKILL_ID, OWNER, OWNER, NOW);
        verify(audit).record(eq(OWNER), eq("REVIEWER_REVOKED"), eq("SKILL_REVIEWER_ASSIGNMENT"),
                eq(SKILL_ID), eq("request-1"), eq("127.0.0.1"), eq("test-agent"), anyString());
        // T-005 mechanism is invoked in the same transaction while the Skill row is locked.
        verify(revokeAutopublish).afterRevoke(SKILL_ID, OWNER, "request-1", "127.0.0.1", "test-agent");
    }

    @Test
    void selfRevokeOfANonActiveSeatFailsClosedWithoutAuditOrSystemPublication() {
        when(policy.revoke(SKILL_ID, OWNER, OWNER, NOW)).thenReturn(false);

        DomainNotFoundException error = assertThrows(DomainNotFoundException.class,
                () -> service.revokeSelf(SKILL_ID, null, OWNER, null));

        assertEquals("review.reviewer.notFound", error.messageCode());
        verifyNoInteractions(audit, revokeAutopublish);
    }

    @Test
    void selfRevokeByANonOwnerIsDeniedBeforeRevokeAndSystemPublication() {
        DomainForbiddenException error = assertThrows(DomainForbiddenException.class,
                () -> service.revokeSelf(SKILL_ID, null, OTHER, null));

        assertEquals("error.skill.access.denied", error.messageCode());
        verify(policy, never()).revoke(any(), anyString(), anyString(), any());
        verifyNoInteractions(audit, revokeAutopublish);
    }

    @Test
    void selfAssignmentStaysAvailableEvenWhenDesignatedReviewerModeIsOff() {
        // The policy object is unchanged here: the self route depends on ownership, not on mode.
        lenient().when(policy.isEnabled()).thenReturn(false);
        lenient().when(conversionRestriction.getIfAvailable()).thenReturn(null);

        service.assignSelf(SKILL_ID, null, OWNER, null);

        verify(policy).assign(SKILL_ID, OWNER, OWNER, NOW);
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
