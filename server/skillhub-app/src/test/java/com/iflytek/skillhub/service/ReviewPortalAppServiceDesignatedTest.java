package com.iflytek.skillhub.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.iflytek.skillhub.auth.rbac.RbacService;
import com.iflytek.skillhub.domain.audit.AuditLogService;
import com.iflytek.skillhub.domain.namespace.Namespace;
import com.iflytek.skillhub.domain.namespace.NamespaceRepository;
import com.iflytek.skillhub.domain.review.DesignatedReviewPolicy;
import com.iflytek.skillhub.domain.review.ReviewPermissionChecker;
import com.iflytek.skillhub.domain.review.ReviewService;
import com.iflytek.skillhub.domain.review.ReviewTask;
import com.iflytek.skillhub.domain.review.ReviewTaskRepository;
import com.iflytek.skillhub.domain.shared.exception.DomainForbiddenException;
import com.iflytek.skillhub.domain.suite.SkillSuiteLifecycleService;
import com.iflytek.skillhub.dto.ReviewScopeResponse;
import com.iflytek.skillhub.dto.ReviewTaskResponse;
import com.iflytek.skillhub.observability.RequestIdAccessor;
import com.iflytek.skillhub.repository.GovernanceQueryRepository;
import com.iflytek.skillhub.repository.ReviewProgressQueryRepository;
import com.iflytek.skillhub.repository.ReviewQueueQueryRepository;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Page;

/**
 * Review-center authorization in designated-reviewer mode: an assigned reviewer reaches only the
 * templates assigned to them; an unassigned user gets no queue; platform admins keep oversight
 * visibility but the approval flag still comes from the designated policy.
 */
class ReviewPortalAppServiceDesignatedTest {

    private static final Long SKILL_ID = 30L;
    private static final Long NAMESPACE_ID = 20L;
    private static final String REVIEWER = "reviewer-1";

    private final ReviewQueueQueryRepository reviewQueueQueryRepository = mock(ReviewQueueQueryRepository.class);
    private final ReviewPermissionChecker reviewPermissionChecker = mock(ReviewPermissionChecker.class);
    private final ReviewService reviewService = mock(ReviewService.class);
    private final ReviewTaskRepository reviewTaskRepository = mock(ReviewTaskRepository.class);
    private final NamespaceRepository namespaceRepository = mock(NamespaceRepository.class);
    private final GovernanceQueryRepository governanceQueryRepository = mock(GovernanceQueryRepository.class);
    private final ReviewProgressQueryRepository reviewProgressQueryRepository = mock(ReviewProgressQueryRepository.class);
    private final RbacService rbacService = mock(RbacService.class);
    private final AuditLogService auditLogService = mock(AuditLogService.class);
    private final RequestIdAccessor requestIdAccessor = mock(RequestIdAccessor.class);
    private final SkillSuiteLifecycleService suiteLifecycleService = mock(SkillSuiteLifecycleService.class);
    private final DesignatedReviewPolicy policy = mock(DesignatedReviewPolicy.class);

    private ReviewPortalAppService service;

    @BeforeEach
    void setUp() {
        service = new ReviewPortalAppService(reviewService, reviewTaskRepository, namespaceRepository,
                governanceQueryRepository, reviewProgressQueryRepository, rbacService, auditLogService,
                requestIdAccessor, suiteLifecycleService, reviewQueueQueryRepository, reviewPermissionChecker);
        service.setDesignatedReviewPolicy(policy);
        org.mockito.Mockito.lenient().when(policy.isEnabled()).thenReturn(true);
        org.mockito.Mockito.lenient().when(rbacService.getUserRoleCodes(any())).thenReturn(Set.of());
    }

    @Test
    void assignedReviewerQueueIsFilteredToTheirTemplates() {
        when(policy.hasActiveAssignments(REVIEWER)).thenReturn(true);
        when(reviewQueueQueryRepository.list(any(), eq(false), eq(Set.of()), any()))
                .thenReturn(Page.empty());
        when(governanceQueryRepository.getReviewTaskResponses(List.of())).thenReturn(List.of());

        service.listReviewQueue("PENDING", null, "", null, null, null, 0, 20, "DESC", REVIEWER, Map.of());

        verify(reviewQueueQueryRepository).list(
                new ReviewQueueQueryRepository.Filter("PENDING", null, "", null, null, null, REVIEWER),
                false, Set.of(), org.springframework.data.domain.PageRequest.of(0, 20,
                        org.springframework.data.domain.Sort.by(
                                org.springframework.data.domain.Sort.Direction.DESC, "submittedAt")
                                .and(org.springframework.data.domain.Sort.by(
                                        org.springframework.data.domain.Sort.Direction.DESC, "id"))));
    }

    @Test
    void unassignedUserWithoutRolesGetsNoReviewQueue() {
        when(policy.hasActiveAssignments("outsider")).thenReturn(false);

        assertThrows(DomainForbiddenException.class,
                () -> service.listReviewQueue("PENDING", null, "", null, null, null, 0, 20, "DESC",
                        "outsider", Map.of()));

        verify(reviewQueueQueryRepository, never()).list(any(), anyBoolean(), anySet(), any());
    }

    @Test
    void platformReviewAdminKeepsOversightQueueWithoutReviewerFilter() {
        when(rbacService.getUserRoleCodes("platform-admin")).thenReturn(Set.of("SUPER_ADMIN"));
        when(reviewQueueQueryRepository.list(any(), eq(true), eq(Set.of()), any()))
                .thenReturn(Page.empty());
        when(governanceQueryRepository.getReviewTaskResponses(List.of())).thenReturn(List.of());

        service.listReviewQueue("PENDING", null, "", null, null, null, 0, 20, "DESC",
                "platform-admin", Map.of());

        verify(reviewQueueQueryRepository).list(
                new ReviewQueueQueryRepository.Filter("PENDING", null, "", null, null, null, null),
                true, Set.of(), org.springframework.data.domain.PageRequest.of(0, 20,
                        org.springframework.data.domain.Sort.by(
                                org.springframework.data.domain.Sort.Direction.DESC, "submittedAt")
                                .and(org.springframework.data.domain.Sort.by(
                                        org.springframework.data.domain.Sort.Direction.DESC, "id"))));
    }

    @Test
    void assignedReviewerScopesComeFromAssignedTemplates() {
        Namespace namespace = new Namespace("templates", "Templates", "owner");
        setId(namespace, NAMESPACE_ID);
        when(policy.hasActiveAssignments(REVIEWER)).thenReturn(true);
        when(policy.assignedNamespaceIds(REVIEWER)).thenReturn(List.of(NAMESPACE_ID));
        when(namespaceRepository.findByIdIn(List.of(NAMESPACE_ID))).thenReturn(List.of(namespace));

        List<ReviewScopeResponse> scopes = service.listReviewScopes(REVIEWER, Map.of());

        assertEquals(1, scopes.size());
        assertEquals("templates", scopes.getFirst().slug());
    }

    @Test
    void reviewerManagerGetsReadOnlyOversightOfScopesQueueAndDetail() {
        when(rbacService.getUserRoleCodes("manager")).thenReturn(Set.of("REVIEWER_MANAGER"));
        Namespace team = new Namespace("team", "Team", "owner");
        team.setType(com.iflytek.skillhub.domain.namespace.NamespaceType.TEAM);
        Namespace global = new Namespace("global", "Global", "owner");
        global.setType(com.iflytek.skillhub.domain.namespace.NamespaceType.GLOBAL);
        setId(global, NAMESPACE_ID);
        when(namespaceRepository.findAll()).thenReturn(List.of(team, global));

        assertThatSlugs(service.listReviewScopes("manager", Map.of()), "global", "team");

        when(reviewQueueQueryRepository.list(any(), eq(true), eq(Set.of()), any()))
                .thenReturn(org.springframework.data.domain.Page.empty());
        when(governanceQueryRepository.getReviewTaskResponses(List.of())).thenReturn(List.of());
        service.listReviewQueue("PENDING", null, "", null, null, null, 0, 20, "DESC", "manager", Map.of());

        ReviewTask task = new ReviewTask(101L, SKILL_ID, NAMESPACE_ID, "1.1.0", "author");
        setId(task, 91L);
        ReviewTaskResponse response = new ReviewTaskResponse(91L, 101L, "global", "template", "1.1.0",
                "PENDING", "author", "Author", null, null, null, null, null,
                "SKILL_VERSION", SKILL_ID, 101L, "template");
        when(reviewTaskRepository.findById(91L)).thenReturn(Optional.of(task));
        when(namespaceRepository.findById(NAMESPACE_ID)).thenReturn(Optional.of(global));
        when(reviewService.canViewReview(eq(task), eq("manager"), any(), any(), any())).thenReturn(true);
        when(reviewService.canReview(eq(task), eq("manager"), any(), any(), any())).thenReturn(false);
        when(governanceQueryRepository.getReviewTaskResponse(task)).thenReturn(response);

        assertFalse(service.getReviewDetail(91L, "manager", Map.of()).canReview());
    }

    @Test
    void platformAdminCanStillManageScopesAndSeeAllNamespaces() {
        when(rbacService.getUserRoleCodes("platform-admin")).thenReturn(Set.of("SKILL_ADMIN"));
        Namespace team = new Namespace("team", "Team", "owner");
        team.setType(com.iflytek.skillhub.domain.namespace.NamespaceType.TEAM);
        Namespace global = new Namespace("global", "Global", "owner");
        global.setType(com.iflytek.skillhub.domain.namespace.NamespaceType.GLOBAL);
        when(namespaceRepository.findAll()).thenReturn(List.of(team, global));

        assertThatSlugs(service.listReviewScopes("platform-admin", Map.of()), "global", "team");
    }

    @Test
    void reviewDetailPermissionComesFromDesignatedPolicy() {
        Namespace namespace = new Namespace("global", "Global", "owner");
        namespace.setType(com.iflytek.skillhub.domain.namespace.NamespaceType.GLOBAL);
        setId(namespace, NAMESPACE_ID);
        ReviewTask task = new ReviewTask(101L, SKILL_ID, NAMESPACE_ID, "1.1.0", "author");
        setId(task, 91L);
        ReviewTaskResponse response = new ReviewTaskResponse(91L, 101L, "global", "template", "1.1.0",
                "PENDING", "author", "Author", null, null, null, null, null,
                "SKILL_VERSION", SKILL_ID, 101L, "template");
        when(reviewTaskRepository.findById(91L)).thenReturn(Optional.of(task));
        when(namespaceRepository.findById(NAMESPACE_ID)).thenReturn(Optional.of(namespace));
        when(reviewService.canViewReview(eq(task), eq(REVIEWER), any(), any(), any())).thenReturn(true);
        when(reviewService.canReview(eq(task), eq(REVIEWER), any(), any(), any())).thenReturn(true);
        when(governanceQueryRepository.getReviewTaskResponse(task)).thenReturn(response);

        assertTrue(service.getReviewDetail(91L, REVIEWER, Map.of()).canReview());

        when(reviewService.canViewReview(eq(task), eq("admin"), any(), any(), any())).thenReturn(true);
        when(reviewService.canReview(eq(task), eq("admin"), any(), any(), any())).thenReturn(false);
        assertFalse(service.getReviewDetail(91L, "admin", Map.of()).canReview());
        verify(reviewPermissionChecker, never()).canReview(any(), any(), any(), any(), any());
    }

    private static void assertThatSlugs(List<ReviewScopeResponse> scopes, String... expected) {
        assertTrue(scopes.stream().map(ReviewScopeResponse::slug).toList().containsAll(java.util.List.of(expected)));
        assertEquals(expected.length, scopes.size());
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
