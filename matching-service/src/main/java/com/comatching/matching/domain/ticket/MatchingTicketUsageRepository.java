package com.comatching.matching.domain.ticket;

import java.time.LocalDateTime;
import java.util.List;

import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 상태는 모두 조건부 UPDATE 로 바꾼다. 요청 스레드와 스케줄러가 겹쳐도 한쪽만 1을 돌려받으므로
 * "완료"와 "환불"이 동시에 성립하지 않는다.
 */
public interface MatchingTicketUsageRepository extends JpaRepository<MatchingTicketUsage, String> {

    /** 매칭 이력과 함께 커밋되거나 함께 취소되어야 하므로 기존 트랜잭션을 요구한다. */
    @Modifying
    @Transactional(propagation = Propagation.MANDATORY)
    @Query("""
            UPDATE MatchingTicketUsage u SET u.status = COMPLETED, u.finishedAt = :now
            WHERE u.requestId = :requestId AND u.status = IN_PROGRESS
            """)
    int complete(String requestId, LocalDateTime now);

    @Modifying
    @Transactional
    @Query("""
            UPDATE MatchingTicketUsage u SET u.status = REFUND_PENDING, u.nextAttemptAt = :leaseUntil
            WHERE u.requestId = :requestId AND u.status = IN_PROGRESS
            """)
    int startRefund(String requestId, LocalDateTime leaseUntil);

    /** 기한이 지난 건을 스케줄러가 가져간다. 처리 중 종료되면 leaseUntil 이후 다시 대상이 된다. */
    @Modifying
    @Transactional
    @Query("""
            UPDATE MatchingTicketUsage u SET u.status = REFUND_PENDING, u.nextAttemptAt = :leaseUntil
            WHERE u.requestId = :requestId AND u.status IN (IN_PROGRESS, REFUND_PENDING)
              AND u.nextAttemptAt <= :now
            """)
    int claimOverdue(String requestId, LocalDateTime now, LocalDateTime leaseUntil);

    @Modifying
    @Transactional
    @Query("""
            UPDATE MatchingTicketUsage u SET u.status = REFUNDED, u.finishedAt = :now, u.lastError = NULL
            WHERE u.requestId = :requestId AND u.status = REFUND_PENDING
            """)
    int markRefunded(String requestId, LocalDateTime now);

    @Modifying
    @Transactional
    @Query("""
            UPDATE MatchingTicketUsage u
            SET u.retryCount = u.retryCount + 1, u.nextAttemptAt = :nextAttemptAt, u.lastError = :error
            WHERE u.requestId = :requestId AND u.status = REFUND_PENDING
            """)
    int scheduleRetry(String requestId, LocalDateTime nextAttemptAt, String error);

    @Query("""
            SELECT u FROM MatchingTicketUsage u
            WHERE u.status IN (IN_PROGRESS, REFUND_PENDING) AND u.nextAttemptAt <= :now
            ORDER BY u.nextAttemptAt
            """)
    List<MatchingTicketUsage> findOverdue(LocalDateTime now, Limit limit);

    /** 스케줄러가 아직 가져가지 못한 만료 건도 회원에게는 환불이 늦어지는 것이므로 함께 센다. */
    @Query("""
            SELECT MIN(u.createdAt) FROM MatchingTicketUsage u
            WHERE u.status = REFUND_PENDING OR (u.status = IN_PROGRESS AND u.nextAttemptAt <= :now)
            """)
    LocalDateTime findOldestUnrefundedSince(LocalDateTime now);
}
