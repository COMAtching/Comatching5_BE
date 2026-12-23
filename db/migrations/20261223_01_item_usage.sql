-- 요청 번호별 아이템 차감·환불 기록. item-service 배포 전에 적용한다. 다시 실행해도 된다.
CREATE TABLE IF NOT EXISTS comatching_item.item_usage (
    request_id VARCHAR(36) NOT NULL PRIMARY KEY,
    member_id BIGINT NOT NULL,
    status VARCHAR(20) NOT NULL,
    items JSON NOT NULL,
    created_at DATETIME(6) NOT NULL,
    refunded_at DATETIME(6) NULL,
    INDEX idx_item_usage_member (member_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
