package com.iflytek.skillhub.infra.jpa;

import com.iflytek.skillhub.domain.review.SkillReviewerAssignment;
import com.iflytek.skillhub.domain.review.SkillReviewerAssignmentRepository;
import com.iflytek.skillhub.domain.review.SkillReviewerAssignmentStatus;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

/** JPA-backed repository for per-template designated reviewer assignments. */
@Repository
public interface SkillReviewerAssignmentJpaRepository
        extends JpaRepository<SkillReviewerAssignment, Long>, SkillReviewerAssignmentRepository {

    @Override
    Optional<SkillReviewerAssignment> findBySkillIdAndReviewerUserId(Long skillId, String reviewerUserId);

    @Override
    List<SkillReviewerAssignment> findBySkillIdAndStatusOrderByAssignedAtAscIdAsc(
            Long skillId, SkillReviewerAssignmentStatus status);

    @Override
    boolean existsBySkillIdAndReviewerUserIdAndStatus(
            Long skillId, String reviewerUserId, SkillReviewerAssignmentStatus status);

    @Override
    boolean existsByReviewerUserIdAndStatus(String reviewerUserId, SkillReviewerAssignmentStatus status);

    @Override
    @Query("""
        SELECT a.skillId FROM SkillReviewerAssignment a
        WHERE a.reviewerUserId = :reviewerUserId AND a.status = com.iflytek.skillhub.domain.review.SkillReviewerAssignmentStatus.ACTIVE
    """)
    List<Long> findActiveSkillIdsByReviewerUserId(@Param("reviewerUserId") String reviewerUserId);
}
