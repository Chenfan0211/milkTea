-- 历史粉丝归属核查记录。V143 负责数据继承，已有商城锁粉关系始终优先。
CREATE TABLE IF NOT EXISTS promotion_fan_migration_review (
    fan_user_id BIGINT UNSIGNED NOT NULL,
    candidate_parent_user_id BIGINT UNSIGNED NOT NULL,
    source VARCHAR(16) NOT NULL,
    reason VARCHAR(32) NOT NULL,
    historical_bound_at DATETIME NULL,
    selected_parent_user_id BIGINT UNSIGNED NULL,
    recorded_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (fan_user_id,source,candidate_parent_user_id,reason),
    KEY idx_fan_migration_review_reason (reason,fan_user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 上线前在数据库副本执行 V142/V143，逐项核查历史归属来源及异常：
-- SELECT binding_source,COUNT(*) FROM user_fan_relation GROUP BY binding_source;
-- SELECT r.*,f.parent_user_id AS current_parent_user_id FROM promotion_fan_migration_review r
-- LEFT JOIN user_fan_relation f ON f.fan_user_id=r.fan_user_id ORDER BY r.fan_user_id,r.reason;
-- 有效候选形成环且尚未归属的用户，运营需经推广管理的纠错接口处理。
