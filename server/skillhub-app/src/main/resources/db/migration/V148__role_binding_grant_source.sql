-- Records how a persistent user role binding was granted: manual (administrator or bootstrap)
-- or ldap (synchronized from a configured directory group at sign-in). Existing rows are manual.
-- Forward-only: uniqueness of (user_id, role_id) stays untouched; no index is added because
-- idx_user_role_binding_user_id already serves the per-user reads and deletes.
ALTER TABLE user_role_binding
    ADD COLUMN grant_source VARCHAR(16) NOT NULL DEFAULT 'manual'
        CHECK (grant_source IN ('manual', 'ldap'));
