CREATE TABLE role_policy (
    role_id VARCHAR(32) PRIMARY KEY,
    permissions VARCHAR(500) NOT NULL,
    revision BIGINT NOT NULL DEFAULT 1,
    changed_by VARCHAR(64),
    changed_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6)
);
INSERT INTO role_policy(role_id,permissions) VALUES
('warehouse','catalog,inventory,parts.edit,issue,request,receive'),
('buyer','catalog,inventory,quotes,quotes.edit,order'),
('supervisor','catalog,inventory,quotes,approve');
CREATE TABLE policy_change (
    role_id VARCHAR(32), revision BIGINT, actor VARCHAR(64) NOT NULL,
    permissions VARCHAR(500) NOT NULL, changed_at TIMESTAMP(6) DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY(role_id,revision)
);
