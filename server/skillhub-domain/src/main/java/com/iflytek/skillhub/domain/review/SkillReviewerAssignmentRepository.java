package com.iflytek.skillhub.domain.review;

import java.util.List;
import java.util.Optional;

/** Domain repository contract for per-template designated reviewer assignments. */
public interface SkillReviewerAssignmentRepository {

    Optional<SkillReviewerAssignment> findBySkillIdAndReviewerUserId(Long skillId, String reviewerUserId);

    List<SkillReviewerAssignment> findBySkillIdAndStatusOrderByAssignedAtAscIdAsc(
            Long skillId, SkillReviewerAssignmentStatus status);

    boolean existsBySkillIdAndReviewerUserIdAndStatus(
            Long skillId, String reviewerUserId, SkillReviewerAssignmentStatus status);

    boolean existsByReviewerUserIdAndStatus(String reviewerUserId, SkillReviewerAssignmentStatus status);

    List<Long> findActiveSkillIdsByReviewerUserId(String reviewerUserId);

    SkillReviewerAssignment save(SkillReviewerAssignment assignment);
}
