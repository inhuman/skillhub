package com.iflytek.skillhub.controller.admin;

import com.iflytek.skillhub.auth.rbac.PlatformPrincipal;
import com.iflytek.skillhub.controller.BaseApiController;
import com.iflytek.skillhub.dto.ApiResponse;
import com.iflytek.skillhub.dto.ApiResponseFactory;
import com.iflytek.skillhub.dto.ReviewerAssignmentRequest;
import com.iflytek.skillhub.dto.ReviewerAssignmentsResponse;
import com.iflytek.skillhub.service.AuditRequestContext;
import com.iflytek.skillhub.service.ReviewerAssignmentAppService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Platform-administrator control over the designated reviewers of one template (Skill).
 *
 * <p>Both the platform administrator and the reviewer manager role may manage the list; neither
 * role grants approval without an active reviewer assignment. These are browser-session routes:
 * {@code /api/v1/admin/**} is deliberately unreachable with ordinary client API tokens, so
 * review/manage authority is never minted into a client token.</p>
 */
@RestController
@RequestMapping("/api/v1/admin/review-templates")
@PreAuthorize("hasAnyRole('SUPER_ADMIN', 'REVIEWER_MANAGER')")
public class AdminReviewTemplateController extends BaseApiController {

    private final ReviewerAssignmentAppService reviewerAssignments;

    public AdminReviewTemplateController(ApiResponseFactory responseFactory,
                                         ReviewerAssignmentAppService reviewerAssignments) {
        super(responseFactory);
        this.reviewerAssignments = reviewerAssignments;
    }

    @GetMapping("/{skillId}/reviewers")
    public ApiResponse<ReviewerAssignmentsResponse> list(@PathVariable Long skillId,
                                                         @AuthenticationPrincipal PlatformPrincipal principal) {
        return ok("response.success.read", reviewerAssignments.list(skillId, principal.userId()));
    }

    @PostMapping("/{skillId}/reviewers")
    public ApiResponse<ReviewerAssignmentsResponse> assign(@PathVariable Long skillId,
                                                           @RequestBody ReviewerAssignmentRequest request,
                                                           @AuthenticationPrincipal PlatformPrincipal principal,
                                                           HttpServletRequest httpRequest) {
        return ok("response.success.updated", reviewerAssignments.assign(
                skillId,
                request != null ? request.userId() : null,
                principal.userId(),
                AuditRequestContext.from(httpRequest)));
    }

    @DeleteMapping("/{skillId}/reviewers/{userId}")
    public ApiResponse<ReviewerAssignmentsResponse> revoke(@PathVariable Long skillId,
                                                           @PathVariable String userId,
                                                           @AuthenticationPrincipal PlatformPrincipal principal,
                                                           HttpServletRequest httpRequest) {
        return ok("response.success.updated", reviewerAssignments.revoke(
                skillId,
                userId,
                principal.userId(),
                AuditRequestContext.from(httpRequest)));
    }
}
