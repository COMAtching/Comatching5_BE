package com.comatching.matching.domain.ticket;

import java.time.LocalDateTime;
import java.util.UUID;

import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * 매칭 한 번에 쓴 이용권의 진행 상태.
 * 차감을 요청하기 전에 저장하므로, 처리 중 서버가 종료돼도 무엇을 환불할지 남는다.
 */
@Entity
@Getter
@Table(name = "matching_ticket_usage", indexes = {
        @Index(name = "idx_ticket_usage_due", columnList = "status, next_attempt_at"),
        @Index(name = "idx_ticket_usage_member", columnList = "member_id, created_at")
})
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class MatchingTicketUsage {

    /** item-service 에 보내는 요청 번호 */
    @Id
    @Column(name = "request_id", length = 36)
    private String requestId;

    @Column(name = "member_id", nullable = false)
    private Long memberId;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(nullable = false, length = 20)
    private MatchingTicketUsageStatus status;

    @Column(name = "retry_count", nullable = false)
    private int retryCount;

    /** 이 시각까지 끝나지 않으면 스케줄러가 환불한다. */
    @Column(name = "next_attempt_at", nullable = false)
    private LocalDateTime nextAttemptAt;

    @Column(name = "last_error", length = 500)
    private String lastError;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "finished_at")
    private LocalDateTime finishedAt;

    public static MatchingTicketUsage start(Long memberId, LocalDateTime now, LocalDateTime deadline) {
        MatchingTicketUsage usage = new MatchingTicketUsage();
        usage.requestId = UUID.randomUUID().toString();
        usage.memberId = memberId;
        usage.status = MatchingTicketUsageStatus.IN_PROGRESS;
        usage.nextAttemptAt = deadline;
        usage.createdAt = now;
        return usage;
    }
}
