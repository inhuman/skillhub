package com.iflytek.skillhub.controller.admin;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.iflytek.skillhub.auth.device.DeviceAuthService;
import com.iflytek.skillhub.auth.rbac.PlatformPrincipal;
import com.iflytek.skillhub.domain.namespace.NamespaceMemberRepository;
import com.iflytek.skillhub.dto.ReviewerAssignmentsResponse;
import com.iflytek.skillhub.service.ReviewerAssignmentAppService;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/**
 * HTTP surface of the admin reviewer-assignment endpoints: platform admin only, session-only
 * (never reachable with client API tokens), and both the API and the web prefix share the rules.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AdminReviewTemplateControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private ReviewerAssignmentAppService reviewerAssignments;

    @MockitoBean
    private NamespaceMemberRepository namespaceMemberRepository;

    @MockitoBean
    private DeviceAuthService deviceAuthService;

    private final ReviewerAssignmentsResponse response = new ReviewerAssignmentsResponse(30L, List.of(
            new ReviewerAssignmentsResponse.ReviewerAssignmentItem(
                    "bob", "Bob Reviewer", "admin-1", Instant.parse("2026-06-01T10:00:00Z"))));

    @Test
    void platformAdminListsAssignsAndRevokesReviewers() throws Exception {
        when(reviewerAssignments.list(30L, "admin-1")).thenReturn(response);
        when(reviewerAssignments.assign(eq(30L), eq("bob"), eq("admin-1"), any())).thenReturn(response);
        when(reviewerAssignments.revoke(eq(30L), eq("bob"), eq("admin-1"), any())).thenReturn(response);

        mockMvc.perform(get("/api/v1/admin/review-templates/30/reviewers").with(auth("admin-1", "SUPER_ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.skillId").value(30))
                .andExpect(jsonPath("$.data.reviewers[0].userId").value("bob"))
                .andExpect(jsonPath("$.data.reviewers[0].displayName").value("Bob Reviewer"));

        mockMvc.perform(post("/api/v1/admin/review-templates/30/reviewers")
                        .with(auth("admin-1", "SUPER_ADMIN"))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"userId\":\"bob\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reviewers[0].userId").value("bob"));

        mockMvc.perform(delete("/api/v1/admin/review-templates/30/reviewers/bob")
                        .with(auth("admin-1", "SUPER_ADMIN"))
                        .with(csrf()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reviewers[0].userId").value("bob"));

        verify(reviewerAssignments).list(30L, "admin-1");
        verify(reviewerAssignments).assign(eq(30L), eq("bob"), eq("admin-1"), any());
        verify(reviewerAssignments).revoke(eq(30L), eq("bob"), eq("admin-1"), any());
    }

    @Test
    void reviewerManagerListsAssignsAndRevokesReviewers() throws Exception {
        when(reviewerAssignments.list(30L, "manager-1")).thenReturn(response);
        when(reviewerAssignments.assign(eq(30L), eq("bob"), eq("manager-1"), any())).thenReturn(response);
        when(reviewerAssignments.revoke(eq(30L), eq("bob"), eq("manager-1"), any())).thenReturn(response);

        mockMvc.perform(get("/api/v1/admin/review-templates/30/reviewers")
                        .with(auth("manager-1", "REVIEWER_MANAGER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.skillId").value(30))
                .andExpect(jsonPath("$.data.reviewers[0].userId").value("bob"));

        mockMvc.perform(post("/api/v1/admin/review-templates/30/reviewers")
                        .with(auth("manager-1", "REVIEWER_MANAGER"))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"userId\":\"bob\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reviewers[0].userId").value("bob"));

        mockMvc.perform(delete("/api/v1/admin/review-templates/30/reviewers/bob")
                        .with(auth("manager-1", "REVIEWER_MANAGER"))
                        .with(csrf()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reviewers[0].userId").value("bob"));

        verify(reviewerAssignments).list(30L, "manager-1");
        verify(reviewerAssignments).assign(eq(30L), eq("bob"), eq("manager-1"), any());
        verify(reviewerAssignments).revoke(eq(30L), eq("bob"), eq("manager-1"), any());
    }

    @Test
    void userManagementRoutesStaySuperAdminOnlyForReviewerManager() throws Exception {
        mockMvc.perform(get("/api/v1/admin/users").with(auth("manager-1", "REVIEWER_MANAGER")))
                .andExpect(status().isForbidden());
    }

    @Test
    void nonAdminReviewerRoleCannotManageAssignments() throws Exception {
        mockMvc.perform(get("/api/v1/admin/review-templates/30/reviewers").with(auth("skill-admin", "SKILL_ADMIN")))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/v1/admin/review-templates/30/reviewers")
                        .with(auth("skill-admin", "SKILL_ADMIN"))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"userId\":\"bob\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(delete("/api/v1/admin/review-templates/30/reviewers/bob")
                        .with(auth("skill-admin", "SKILL_ADMIN"))
                        .with(csrf()))
                .andExpect(status().isForbidden());

        verifyNoInteractions(reviewerAssignments);
    }

    @Test
    void anonymousCallerIsRejectedBeforeTheService() throws Exception {
        mockMvc.perform(get("/api/v1/admin/review-templates/30/reviewers"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/v1/admin/review-templates/30/reviewers")
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"userId\":\"bob\"}"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(delete("/api/v1/admin/review-templates/30/reviewers/bob").with(csrf()))
                .andExpect(status().isUnauthorized());

        verifyNoInteractions(reviewerAssignments);
    }

    private static RequestPostProcessor auth(String userId, String role) {
        PlatformPrincipal principal = new PlatformPrincipal(userId, userId, userId + "@example.invalid",
                null, "session", Set.of(role));
        UsernamePasswordAuthenticationToken token = new UsernamePasswordAuthenticationToken(
                principal, null, List.of(new SimpleGrantedAuthority("ROLE_" + role)));
        return authentication(token);
    }
}
