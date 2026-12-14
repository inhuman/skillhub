package com.iflytek.skillhub.controller.portal;

import com.iflytek.skillhub.auth.rbac.PlatformPrincipal;
import com.iflytek.skillhub.controller.BaseApiController;
import com.iflytek.skillhub.controller.support.SkillPackageArchiveExtractor;
import com.iflytek.skillhub.domain.shared.exception.DomainBadRequestException;
import com.iflytek.skillhub.domain.shared.exception.DomainForbiddenException;
import com.iflytek.skillhub.domain.skill.service.SkillPublishService;
import com.iflytek.skillhub.domain.skill.validation.PackageEntry;
import com.iflytek.skillhub.dto.ApiResponse;
import com.iflytek.skillhub.dto.ApiResponseFactory;
import com.iflytek.skillhub.dto.PublishResponse;
import com.iflytek.skillhub.ratelimit.RateLimit;
import com.iflytek.skillhub.service.AuditRequestContext;
import com.iflytek.skillhub.service.SkillProposalAppService;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.List;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * Edit proposals for existing templates (Skill records).
 *
 * <p>A proposal uploads a SKILL.md-compatible package based on one published version. It creates a
 * new pending version under the existing template; it never replaces a published version and never
 * moves the latest pointer. Both the versioned API and the web prefix expose the same operation.</p>
 */
@RestController
@RequestMapping({"/api/v1/skills", "/api/web/skills"})
public class SkillProposalController extends BaseApiController {

    private final SkillProposalAppService proposals;
    private final SkillPackageArchiveExtractor archiveExtractor;

    public SkillProposalController(SkillProposalAppService proposals,
                                   SkillPackageArchiveExtractor archiveExtractor,
                                   ApiResponseFactory responseFactory) {
        super(responseFactory);
        this.proposals = proposals;
        this.archiveExtractor = archiveExtractor;
    }

    @PostMapping(value = "/{namespace}/{slug}/proposals", consumes = "multipart/form-data")
    @RateLimit(category = "publish", authenticated = 10, anonymous = 0)
    public ApiResponse<PublishResponse> propose(@PathVariable String namespace,
                                                @PathVariable String slug,
                                                @RequestParam("file") MultipartFile file,
                                                @RequestParam("baseVersion") String baseVersion,
                                                @RequestParam(value = "confirmWarnings", defaultValue = "false")
                                                boolean confirmWarnings,
                                                @RequestParam(value = "changelog", required = false)
                                                String changelog,
                                                @AuthenticationPrincipal PlatformPrincipal principal,
                                                HttpServletRequest request) throws IOException {
        if (principal == null) {
            throw new DomainForbiddenException("error.auth.required");
        }
        List<PackageEntry> entries;
        List<String> warnings;
        try {
            SkillPackageArchiveExtractor.ExtractionResult extracted = archiveExtractor.extractWithWarnings(file);
            entries = extracted.entries();
            warnings = extracted.warnings();
        } catch (IllegalArgumentException invalid) {
            throw new DomainBadRequestException("error.skill.publish.package.invalid", invalid.getMessage());
        }
        if (!confirmWarnings && !warnings.isEmpty()) {
            throw new DomainBadRequestException(
                    "error.skill.publish.precheck.confirmRequired",
                    String.join("\n", warnings));
        }
        SkillPublishService.PublishResult result = proposals.propose(
                namespace,
                slug,
                entries,
                principal.userId(),
                principal.platformRoles(),
                confirmWarnings,
                baseVersion,
                changelog,
                principal.tokenCapabilities(),
                AuditRequestContext.from(request)
        );
        return ok("response.success.created", new PublishResponse(
                result.skillId(),
                namespace,
                result.slug(),
                result.version().getVersion(),
                result.version().getStatus().name(),
                result.version().getFileCount(),
                result.version().getTotalSize()
        ));
    }
}
