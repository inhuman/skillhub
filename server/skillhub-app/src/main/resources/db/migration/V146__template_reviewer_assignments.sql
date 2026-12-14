-- Per-template designated reviewers and the published base each review task was proposed on.
--
-- A template (Skill) has one reviewer list that applies to its first and all following versions.
-- Approval is recorded on the specific review_task and is checked against the published base at
-- decision time; published versions and latest are never overwritten in place.
CREATE TABLE skill_reviewer_assignment (
    id BIGSERIAL PRIMARY KEY,
    skill_id BIGINT NOT NULL REFERENCES skill(id) ON DELETE CASCADE,
    reviewer_user_id VARCHAR(128) NOT NULL,
    status VARCHAR(16) NOT NULL CHECK (status IN ('ACTIVE', 'REVOKED')),
    assigned_by VARCHAR(128) NOT NULL,
    assigned_at TIMESTAMPTZ NOT NULL,
    revoked_by VARCHAR(128),
    revoked_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT uq_skill_reviewer_assignment UNIQUE (skill_id, reviewer_user_id)
);

CREATE INDEX idx_skill_reviewer_assignment_reviewer
    ON skill_reviewer_assignment (reviewer_user_id, status);
CREATE INDEX idx_skill_reviewer_assignment_skill_status
    ON skill_reviewer_assignment (skill_id, status);

ALTER TABLE review_task ADD COLUMN base_version_id BIGINT;
