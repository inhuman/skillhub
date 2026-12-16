package com.iflytek.skillhub.controller.portal;

import com.iflytek.skillhub.auth.rbac.PlatformPrincipal;
import com.iflytek.skillhub.controller.BaseApiController;
import com.iflytek.skillhub.domain.shared.exception.DomainForbiddenException;
import com.iflytek.skillhub.dto.ApiResponse;
import com.iflytek.skillhub.dto.ApiResponseFactory;
import com.iflytek.skillhub.dto.ReviewerAssignmentRequest;
import com.iflytek.skillhub.dto.ReviewerAssignmentsResponse;
import com.iflytek.skillhub.service.AuditRequestContext;
import com.iflytek.skillhub.service.SelfAssignmentAppService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Self-service designated-reviewer seat of a template (Skill) for its responsible user.
 *
 * <p>GET reports the caller's own active seat, POST assigns the caller as a reviewer, DELETE
 * removes the caller. Naming any other user is refused with 403; reviewer managers and platform
 * administrators keep using the admin endpoints. All three routes are session-only:
 * {@code SESSION_ONLY_ROUTES} and the API-token policies deny every client token, so
 * review/manage authority is never minted into a client token.</p>
 */
@RestController
@RequestMapping({"/api/v1/skills", "/api/web/skills"})
public class SkillReviewerSelfController extends BaseApiController {

    private final SelfAssignmentAppService selfAssignments;

    public SkillReviewerSelfController(ApiResponseFactory responseFactory,
                                       SelfAssignmentAppService selfAssignments) {
        super(responseFactory);
        this.selfAssignments = selfAssignments;
    }

    @GetMapping("/id/{skillId}/reviewers/self")
    public ApiResponse<ReviewerAssignmentsResponse> listSelf(
            @PathVariable Long skillId,
            @AuthenticationPrincipal PlatformPrincipal principal) {
        assertSession(principal);
        return ok("response.success.read", selfAssignments.listSelfSeat(skillId, principal.userId()));
    }

    @PostMapping("/id/{skillId}/reviewers/self")
    public ApiResponse<ReviewerAssignmentsResponse> assignSelf(
            @PathVariable Long skillId,
            @RequestBody(required = false) ReviewerAssignmentRequest request,
            @AuthenticationPrincipal PlatformPrincipal principal,
            HttpServletRequest httpRequest) {
        assertSession(principal);
        String requestedUserId = request != null ? request.userId() : null;
        return ok("response.success.updated", selfAssignments.assignSelf(
                skillId, requestedUserId, principal.userId(), AuditRequestContext.from(httpRequest)));
    }

    @DeleteMapping("/id/{skillId}/reviewers/self")
    public ApiResponse<ReviewerAssignmentsResponse> revokeSelf(
            @PathVariable Long skillId,
            @RequestBody(required = false) ReviewerAssignmentRequest request,
            @AuthenticationPrincipal PlatformPrincipal principal,
            HttpServletRequest httpRequest) {
        assertSession(principal);
        String requestedUserId = request != null ? request.userId() : null;
        return ok("response.success.updated", selfAssignments.revokeSelf(
                skillId, requestedUserId, principal.userId(), AuditRequestContext.from(httpRequest)));
    }

    private void assertSession(PlatformPrincipal principal) {
        if (principal == null) {
            throw new DomainForbiddenException("error.auth.required");
        }
        if (principal.tokenCapabilities() != null) {
            throw new DomainForbiddenException("review.selfAssignment.tokenNotAllowed");
        }
    }
}
