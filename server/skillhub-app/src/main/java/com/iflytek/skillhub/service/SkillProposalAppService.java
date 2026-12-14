package com.iflytek.skillhub.service;

import com.iflytek.skillhub.domain.audit.AuditDetail;
import com.iflytek.skillhub.domain.audit.AuditLogService;
import com.iflytek.skillhub.domain.skill.service.SkillPublishService;
import com.iflytek.skillhub.domain.skill.validation.PackageEntry;
import com.iflytek.skillhub.observability.RequestIdAccessor;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Application entry for proposing an edit to an existing template as a new pending version.
 *
 * <p>Any authenticated actor may propose; the domain service pins the proposal to the current latest
 * published version, creates only a new pending version and records the audit trail. Publishing
 * still requires the designated reviewer decision.</p>
 */
@Service
public class SkillProposalAppService {

    private final SkillPublishService publications;
    private final AuditLogService audit;
    private final RequestIdAccessor requestIds;

    public SkillProposalAppService(SkillPublishService publications,
                                   AuditLogService audit,
                                   RequestIdAccessor requestIds) {
        this.publications = publications;
        this.audit = audit;
        this.requestIds = requestIds;
    }

    @Transactional
    public SkillPublishService.PublishResult propose(String namespace,
                                                     String slug,
                                                     List<PackageEntry> entries,
                                                     String actor,
                                                     Set<String> platformRoles,
                                                     boolean confirmWarnings,
                                                     String baseVersion,
                                                     String changelog,
                                                     Set<String> tokenCapabilities,
                                                     AuditRequestContext auditContext) {
        SkillPublishService.PublishResult result = publications.proposeEditFromEntries(
                namespace,
                slug,
                entries,
                actor,
                platformRoles,
                confirmWarnings,
                baseVersion,
                changelog,
                tokenCapabilities
        );
        audit.record(actor, "SKILL_PROPOSAL_SUBMITTED", "SKILL_VERSION", result.version().getId(),
                requestIds.current(),
                auditContext != null ? auditContext.clientIp() : null,
                auditContext != null ? auditContext.userAgent() : null,
                AuditDetail.builder()
                        .put("skillId", result.skillId())
                        .put("version", result.version().getVersion())
                        .put("baseVersion", baseVersion)
                        .build());
        return result;
    }
}
