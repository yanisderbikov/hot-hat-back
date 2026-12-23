-- ADMIN + DELEGATE grants owner capabilities. Only the original account
-- holds OWNER. Keep ux_account_role_single_owner and existing grants intact.
ALTER TABLE v2.account_role
    DROP CONSTRAINT ck_account_role_role,
    ADD CONSTRAINT ck_account_role_role CHECK (role IN ('ADMIN', 'OWNER', 'DELEGATE'));
