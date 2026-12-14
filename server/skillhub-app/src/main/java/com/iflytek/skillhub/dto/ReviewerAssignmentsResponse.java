package com.iflytek.skillhub.dto;

import java.time.Instant;
import java.util.List;

/** Active designated reviewers of one template (Skill). */
public record ReviewerAssignmentsResponse(
        Long skillId,
        List<ReviewerAssignmentItem> reviewers
) {
    public record ReviewerAssignmentItem(
            String userId,
            String displayName,
            String assignedBy,
            Instant assignedAt
    ) {
    }
}
