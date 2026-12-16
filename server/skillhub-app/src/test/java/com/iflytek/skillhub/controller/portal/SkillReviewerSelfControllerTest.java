package com.iflytek.skillhub.controller.portal;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.iflytek.skillhub.auth.device.DeviceAuthService;
import com.iflytek.skillhub.auth.rbac.PlatformPrincipal;
import com.iflytek.skillhub.auth.token.ApiTokenService;
import com.iflytek.skillhub.domain.namespace.NamespaceMemberRepository;
import com.iflytek.skillhub.domain.user.UserAccount;
import com.iflytek.skillhub.domain.user.UserAccountRepository;
import com.iflytek.skillhub.domain.shared.exception.DomainForbiddenException;
import com.iflytek.skillhub.dto.ReviewerAssignmentsResponse;
import com.iflytek.skillhub.service.SelfAssignmentAppService;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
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
 * HTTP surface of the self-service designated-reviewer seat: session-only, current principal
 * only, and both the API and web prefixes share the same rules. Reviewer managers and platform
 * administrators keep the admin endpoints unchanged.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SkillReviewerSelfControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private SelfAssignmentAppService selfAssignments;

    @MockitoBean
    private NamespaceMemberRepository namespaceMemberRepository;

    @MockitoBean
    private DeviceAuthService deviceAuthService;

    @MockitoBean
    private ApiTokenService tokens;

    @Autowired
    private UserAccountRepository users;

    private String tokenUserId;

    @BeforeEach
    void setUpTokenUser() {
        tokenUserId = "self-token-" + UUID.randomUUID();
        users.save(new UserAccount(tokenUserId, "Token Owner", tokenUserId + "@example.test", ""));
    }

    private final ReviewerAssignmentsResponse response = new ReviewerAssignmentsResponse(30L, List.of(
            new ReviewerAssignmentsResponse.ReviewerAssignmentItem(
                    "owner-1", "Owner One", "owner-1", Instant.parse("2026-06-01T10:00:00Z"))));

    @Test
    void ownerReadsOwnSeatOnBothPrefixesForHydration() throws Exception {
        when(selfAssignments.listSelfSeat(eq(30L), eq("owner-1"))).thenReturn(response);

        for (String prefix : List.of("/api/v1", "/api/web")) {
            mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                            .get(prefix + "/skills/id/30/reviewers/self")
                            .with(auth("owner-1", "USER", "session")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.skillId").value(30))
                    .andExpect(jsonPath("$.data.reviewers[0].userId").value("owner-1"));
        }

        verify(selfAssignments, org.mockito.Mockito.times(2)).listSelfSeat(eq(30L), eq("owner-1"));
    }

    @Test
    void seatReadIsRefusedForAnonymousAndApiTokenPrincipals() throws Exception {
        for (String prefix : List.of("/api/v1", "/api/web")) {
            mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                            .get(prefix + "/skills/id/30/reviewers/self"))
                    .andExpect(status().isUnauthorized());
            mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                            .get(prefix + "/skills/id/30/reviewers/self")
                            .with(auth("owner-1", "USER", "api_token")))
                    .andExpect(status().isForbidden());
        }

        verifyNoInteractions(selfAssignments);
    }

    @Test
    void ownerAssignsAndRevokesThemselvesOnBothPrefixes() throws Exception {
        when(selfAssignments.assignSelf(eq(30L), any(), eq("owner-1"), any())).thenReturn(response);
        when(selfAssignments.revokeSelf(eq(30L), any(), eq("owner-1"), any())).thenReturn(response);

        for (String prefix : List.of("/api/v1", "/api/web")) {
            mockMvc.perform(post(prefix + "/skills/id/30/reviewers/self")
                            .with(auth("owner-1", "USER", "session"))
                            .with(csrf())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.skillId").value(30))
                    .andExpect(jsonPath("$.data.reviewers[0].userId").value("owner-1"));

            mockMvc.perform(delete(prefix + "/skills/id/30/reviewers/self")
                            .with(auth("owner-1", "USER", "session"))
                            .with(csrf()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.reviewers[0].userId").value("owner-1"));
        }

        verify(selfAssignments, org.mockito.Mockito.times(2)).assignSelf(eq(30L), any(), eq("owner-1"), any());
        verify(selfAssignments, org.mockito.Mockito.times(2)).revokeSelf(eq(30L), any(), eq("owner-1"), any());
    }

    @Test
    void anonymousCallerIsRejectedBeforeTheService() throws Exception {
        for (String prefix : List.of("/api/v1", "/api/web")) {
            mockMvc.perform(post(prefix + "/skills/id/30/reviewers/self")
                            .with(csrf())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{}"))
                    .andExpect(status().isUnauthorized());
            mockMvc.perform(delete(prefix + "/skills/id/30/reviewers/self").with(csrf()))
                    .andExpect(status().isUnauthorized());
        }

        verifyNoInteractions(selfAssignments);
    }

    @Test
    void apiTokenPrincipalIsRefusedBeforeTheService() throws Exception {
        for (String prefix : List.of("/api/v1", "/api/web")) {
            mockMvc.perform(post(prefix + "/skills/id/30/reviewers/self")
                            .with(auth("owner-1", "USER", "api_token"))
                            .with(csrf())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{}"))
                    .andExpect(status().isForbidden());
            mockMvc.perform(delete(prefix + "/skills/id/30/reviewers/self")
                            .with(auth("owner-1", "USER", "api_token"))
                            .with(csrf()))
                    .andExpect(status().isForbidden());
        }

        verifyNoInteractions(selfAssignments);
    }

    @Test
    void everyClientTokenScopeIsDeniedByTheRoutePolicyWithTheApiTokenEnvelope() throws Exception {
        String rawToken = "self-assign-test-" + UUID.randomUUID();
        var token = new com.iflytek.skillhub.auth.entity.ApiToken(tokenUserId, "self", "self", "test-hash",
                "[\"skill:read\",\"skill:submit\",\"skill:publish-private\",\"skill:manage\",\"skill:delete\",\"suite:legacy-write\",\"token:manage\"]");
        when(tokens.validateToken(rawToken)).thenReturn(Optional.of(token));

        for (String prefix : List.of("/api/v1", "/api/web")) {
            mockMvc.perform(post(prefix + "/skills/id/30/reviewers/self")
                            .header("Authorization", "Bearer " + rawToken)
                            .with(csrf())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{}"))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.errorCode").value("error.apiToken.endpoint.unsupported"));

            mockMvc.perform(delete(prefix + "/skills/id/30/reviewers/self")
                            .header("Authorization", "Bearer " + rawToken)
                            .with(csrf()))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.errorCode").value("error.apiToken.endpoint.unsupported"));
        }

        verifyNoInteractions(selfAssignments);
    }

    @Test
    void nonOwnerAndAnotherUserTargetStayForbiddenFromTheService() throws Exception {
        when(selfAssignments.assignSelf(eq(30L), any(), eq("stranger"), any()))
                .thenThrow(new DomainForbiddenException("error.skill.access.denied", "example-template"));
        when(selfAssignments.assignSelf(eq(30L), eq("other-1"), eq("owner-1"), any()))
                .thenThrow(new DomainForbiddenException("review.selfAssignment.selfOnly"));
        when(selfAssignments.revokeSelf(eq(30L), eq("other-1"), eq("owner-1"), any()))
                .thenThrow(new DomainForbiddenException("review.selfAssignment.selfOnly"));

        mockMvc.perform(post("/api/web/skills/id/30/reviewers/self")
                        .with(auth("stranger", "USER", "session"))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isForbidden());

        mockMvc.perform(post("/api/web/skills/id/30/reviewers/self")
                        .with(auth("owner-1", "USER", "session"))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"userId\":\"other-1\"}"))
                .andExpect(status().isForbidden());

        mockMvc.perform(delete("/api/web/skills/id/30/reviewers/self")
                        .with(auth("owner-1", "USER", "session"))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"userId\":\"other-1\"}"))
                .andExpect(status().isForbidden());

        verify(selfAssignments).assignSelf(eq(30L), eq("other-1"), eq("owner-1"), any());
        verify(selfAssignments).revokeSelf(eq(30L), eq("other-1"), eq("owner-1"), any());
    }

    private static RequestPostProcessor auth(String userId, String role, String provider) {
        PlatformPrincipal principal = new PlatformPrincipal(userId, userId, userId + "@example.invalid",
                null, provider, Set.of(role), "api_token".equals(provider) ? Set.of("skill:manage") : null);
        UsernamePasswordAuthenticationToken token = new UsernamePasswordAuthenticationToken(
                principal, null, List.of(new SimpleGrantedAuthority("ROLE_" + role)));
        return authentication(token);
    }
}
