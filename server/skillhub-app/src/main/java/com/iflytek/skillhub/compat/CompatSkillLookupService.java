package com.iflytek.skillhub.compat;

import com.iflytek.skillhub.domain.namespace.Namespace;
import com.iflytek.skillhub.domain.namespace.NamespaceRole;
import com.iflytek.skillhub.domain.namespace.NamespaceRepository;
import com.iflytek.skillhub.domain.namespace.NamespaceType;
import com.iflytek.skillhub.domain.shared.exception.DomainNotFoundException;
import com.iflytek.skillhub.domain.skill.Skill;
import com.iflytek.skillhub.domain.skill.SkillInstallability;
import com.iflytek.skillhub.domain.skill.SkillRepository;
import com.iflytek.skillhub.domain.skill.SkillVersion;
import com.iflytek.skillhub.domain.skill.SkillVersionRepository;
import com.iflytek.skillhub.domain.skill.SkillVersionStatus;
import com.iflytek.skillhub.domain.skill.SkillVisibility;
import com.iflytek.skillhub.domain.skill.VisibilityChecker;
import com.iflytek.skillhub.domain.skill.service.SkillSlugResolutionService;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

/**
 * Compatibility-side lookup helper that centralizes legacy slug resolution and
 * visibility-aware canonical skill loading.
 */
@Service
public class CompatSkillLookupService {

    private static final int LEGACY_SLUG_PUBLISHED_SCORE = 1_000;
    private static final int LEGACY_SLUG_PUBLIC_SCORE = 100;
    private static final int LEGACY_SLUG_GLOBAL_SCORE = 10;

    private final SkillRepository skillRepository;
    private final NamespaceRepository namespaceRepository;
    private final SkillVersionRepository skillVersionRepository;
    private final SkillSlugResolutionService skillSlugResolutionService;
    private final VisibilityChecker visibilityChecker;

    public CompatSkillLookupService(SkillRepository skillRepository,
                                    NamespaceRepository namespaceRepository,
                                    SkillVersionRepository skillVersionRepository,
                                    SkillSlugResolutionService skillSlugResolutionService,
                                    VisibilityChecker visibilityChecker) {
        this.skillRepository = skillRepository;
        this.namespaceRepository = namespaceRepository;
        this.skillVersionRepository = skillVersionRepository;
        this.skillSlugResolutionService = skillSlugResolutionService;
        this.visibilityChecker = visibilityChecker;
    }

    public CompatSkillContext findByLegacySlug(String slug) {
        List<Skill> skills = skillRepository.findBySlug(slug);
        if (skills.isEmpty()) {
            throw new DomainNotFoundException("error.skill.notFound", slug);
        }
        // Batch-fetch all candidate namespaces in a single query to avoid N+1 lookups.
        List<Long> namespaceIds = skills.stream()
                .map(Skill::getNamespaceId)
                .distinct()
                .toList();
        Map<Long, Namespace> namespacesById = namespaceIds.isEmpty()
                ? Map.of()
                : namespaceRepository.findByIdIn(namespaceIds).stream()
                .collect(Collectors.toMap(Namespace::getId, Function.identity()));
        Skill skill = skills.stream()
                .min(Comparator.<Skill>comparingInt(s -> -legacySlugCandidateScore(s, namespacesById))
                        .thenComparing(Skill::getId))
                .orElse(skills.get(0));
        Namespace namespace = namespacesById.get(skill.getNamespaceId());
        if (namespace == null) {
            throw new DomainNotFoundException("error.namespace.notFound", skill.getNamespaceId());
        }
        return new CompatSkillContext(namespace, skill, findLatestVersion(skill));
    }

    public boolean canAccess(Skill skill, String currentUserId, Map<Long, NamespaceRole> userNsRoles) {
        if (skill == null) {
            return false;
        }
        Map<Long, NamespaceRole> roles = userNsRoles != null ? userNsRoles : Map.of();
        return visibilityChecker.canAccess(skill, currentUserId, roles);
    }

    public CompatSkillContext resolveVisible(String namespaceSlug, String skillSlug, String currentUserId) {
        return resolveVisible(namespaceSlug, skillSlug, currentUserId, Map.of());
    }

    public CompatSkillContext resolveVisible(String namespaceSlug,
                                             String skillSlug,
                                             String currentUserId,
                                             Map<Long, NamespaceRole> userNsRoles) {
        Namespace namespace = namespaceRepository.findBySlug(namespaceSlug)
                .orElseThrow(() -> new DomainNotFoundException("error.namespace.notFound", namespaceSlug));
        Skill skill = resolveVisibleSkill(namespace.getId(), skillSlug, currentUserId);
        if (!canAccess(skill, currentUserId, userNsRoles)) {
            throw new DomainNotFoundException("error.skill.notFound", skillSlug);
        }
        return new CompatSkillContext(namespace, skill, findLatestVersion(skill));
    }

    public Optional<SkillVersion> findVersion(Long skillId, String version) {
        if (skillId == null || version == null || version.isBlank()) {
            return Optional.empty();
        }
        return skillVersionRepository.findBySkillIdAndVersion(skillId, version);
    }

    public Optional<SkillVersion> findLatestVersion(Skill skill) {
        if (skill == null || skill.getLatestVersionId() == null) {
            return Optional.empty();
        }
        return skillVersionRepository.findById(skill.getLatestVersionId());
    }

    /**
     * Returns the newest PUBLISHED version of a skill, ignoring an unpublished pointer that may
     * temporarily sit in {@code latestVersionId}. Public compat reads must never surface a
     * draft, pending, rejected, scanning, or yanked version.
     */
    public Optional<SkillVersion> findPublishedVersion(Skill skill) {
        if (skill == null || skill.getId() == null) {
            return Optional.empty();
        }
        if (skill.getLatestVersionId() != null) {
            Optional<SkillVersion> pointed = skillVersionRepository.findById(skill.getLatestVersionId());
            if (pointed.isPresent() && pointed.get().getStatus() == SkillVersionStatus.PUBLISHED) {
                return pointed;
            }
        }
        return skillVersionRepository.findBySkillIdAndStatus(skill.getId(), SkillVersionStatus.PUBLISHED)
                .stream()
                .max(Comparator
                        .comparing(SkillVersion::getPublishedAt, Comparator.nullsFirst(Comparator.naturalOrder()))
                        .thenComparing(SkillVersion::getCreatedAt, Comparator.nullsFirst(Comparator.naturalOrder()))
                        .thenComparing(SkillVersion::getId, Comparator.nullsFirst(Comparator.naturalOrder())));
    }

    /**
     * Resolves a compat download target and proves that it is a published, installable version
     * visible to the caller. Legacy compatibility clients must not learn about unpublished
     * versions through a redirect: an unknown slug, an inaccessible skill, and an unpublished
     * version all fail with the same not-found result.
     */
    public SkillVersion resolveDownloadableVersion(String namespaceSlug,
                                                   String skillSlug,
                                                   String version,
                                                   String currentUserId,
                                                   Map<Long, NamespaceRole> userNsRoles) {
        CompatSkillContext context = resolveVisible(namespaceSlug, skillSlug, currentUserId, userNsRoles);
        return requireDownloadablePublishedVersion(context.skill(), version);
    }

    public SkillVersion requireDownloadablePublishedVersion(Skill skill, String version) {
        if (skill == null) {
            throw new DomainNotFoundException("error.skill.notFound", "unknown");
        }
        if (version == null || version.isBlank() || "latest".equalsIgnoreCase(version)) {
            SkillVersion published = findPublishedVersion(skill).orElse(null);
            if (!SkillInstallability.isInstallableVersion(published)) {
                throw new DomainNotFoundException("error.skill.notFound", skill.getSlug());
            }
            return published;
        }
        SkillVersion exact = findVersion(skill.getId(), version).orElse(null);
        if (exact == null || exact.getStatus() != SkillVersionStatus.PUBLISHED
                || !SkillInstallability.isInstallableVersion(exact)) {
            throw new DomainNotFoundException("error.skill.notFound", skill.getSlug());
        }
        return exact;
    }

    private static int legacySlugCandidateScore(Skill skill, Map<Long, Namespace> namespacesById) {
        Namespace namespace = namespacesById.get(skill.getNamespaceId());
        int score = 0;
        // Bare-slug CLI resolution should prefer installable candidates before namespace defaults.
        if (skill.getLatestVersionId() != null) score += LEGACY_SLUG_PUBLISHED_SCORE;
        if (skill.getVisibility() == SkillVisibility.PUBLIC) score += LEGACY_SLUG_PUBLIC_SCORE;
        if (namespace != null && namespace.getType() == NamespaceType.GLOBAL) score += LEGACY_SLUG_GLOBAL_SCORE;
        return score;
    }

    private Skill resolveVisibleSkill(Long namespaceId, String slug, String currentUserId) {
        try {
            return skillSlugResolutionService.resolve(
                    namespaceId,
                    slug,
                    currentUserId,
                    SkillSlugResolutionService.Preference.PUBLISHED
            );
        } catch (com.iflytek.skillhub.domain.shared.exception.DomainBadRequestException ex) {
            throw new DomainNotFoundException("error.skill.notFound", slug);
        }
    }

    public record CompatSkillContext(Namespace namespace, Skill skill, Optional<SkillVersion> latestVersion) {
    }
}
