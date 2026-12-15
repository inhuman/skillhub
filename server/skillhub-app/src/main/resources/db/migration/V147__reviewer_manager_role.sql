-- Reviewer manager role: manages the per-template designated reviewer lists and reads the review
-- center for oversight, without account management and without approval authority of its own.
-- Approval remains bound to active reviewer assignment, so the approve permission is not granted.
INSERT INTO role (code, name, description, is_system)
VALUES ('REVIEWER_MANAGER', 'Reviewer Manager',
        'Manage designated reviewers and read the review center for oversight', TRUE);

INSERT INTO permission (code, name, group_code)
VALUES
    ('review:read', 'View review center', 'review'),
    ('reviewer:manage', 'Manage designated reviewers', 'review');

INSERT INTO role_permission (role_id, permission_id)
SELECT r.id, p.id FROM role r, permission p
WHERE r.code = 'REVIEWER_MANAGER' AND p.code IN ('review:read', 'reviewer:manage');
