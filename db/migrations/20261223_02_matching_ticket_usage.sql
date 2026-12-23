-- 매칭 한 번에 쓴 이용권의 진행 상태. matching-service 배포 전에 적용한다. 다시 실행해도 된다.
CREATE TABLE IF NOT EXISTS comatching_matching.matching_ticket_usage (
    request_id VARCHAR(36) NOT NULL PRIMARY KEY,
    member_id BIGINT NOT NULL,
    status VARCHAR(20) NOT NULL,
    retry_count INT NOT NULL,
    next_attempt_at DATETIME(6) NOT NULL,
    last_error VARCHAR(500) NULL,
    created_at DATETIME(6) NOT NULL,
    finished_at DATETIME(6) NULL,
    INDEX idx_ticket_usage_due (status, next_attempt_at),
    INDEX idx_ticket_usage_member (member_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
