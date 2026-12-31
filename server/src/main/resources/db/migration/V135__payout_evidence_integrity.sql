-- A provider settlement serial can settle only one local withdrawal per channel.
-- Existing duplicate serials must be reconciled before migration; never delete historical evidence.
ALTER TABLE withdrawal ADD UNIQUE KEY uk_withdrawal_provider_settlement(payout_channel,provider_settlement_no);

-- Contradictory terminal evidence is preserved independently of accounting status.
CREATE TABLE withdrawal_payout_conflict (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY,
    withdrawal_id BIGINT UNSIGNED NOT NULL,
    subject_id BIGINT UNSIGNED NOT NULL,
    observed_status VARCHAR(16) NOT NULL,
    local_status VARCHAR(16) NOT NULL,
    provider_settlement_no VARCHAR(128) NOT NULL,
    gross_amount BIGINT NOT NULL,
    actual_amount BIGINT NOT NULL,
    fee_amount BIGINT NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'OPEN',
    create_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uk_payout_conflict_evidence (withdrawal_id,observed_status,provider_settlement_no,gross_amount,actual_amount,fee_amount),
    KEY idx_payout_conflict_subject (subject_id,status,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
