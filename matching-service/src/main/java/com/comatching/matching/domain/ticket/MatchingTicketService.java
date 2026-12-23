package com.comatching.matching.domain.ticket;

import java.time.LocalDateTime;
import java.util.List;

import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Service;

import com.comatching.common.dto.item.ItemConsumption;
import com.comatching.common.exception.BusinessException;
import com.comatching.common.exception.code.GeneralErrorCode;
import com.comatching.matching.global.exception.MatchingErrorCode;
import com.comatching.matching.infra.client.ItemClient;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import feign.FeignException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 매칭에 쓰는 이용권의 차감과 환불.
 * item-service 호출을 기다리는 동안 DB 커넥션을 잡지 않도록 이 클래스에는 트랜잭션을 걸지 않는다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MatchingTicketService {

    /** 매칭 한 건의 외부 호출 제한 시간을 모두 더한 값보다 넉넉하게 잡는다. */
    private static final long MATCH_DEADLINE_SECONDS = 60;
    private static final long REFUND_LEASE_SECONDS = 30;
    private static final int BATCH_SIZE = 10;
    /** item-service 의 ItemErrorCode.NOT_ENOUGH_ITEM */
    private static final String NOT_ENOUGH_ITEM = "ITEM-001";

    private final MatchingTicketUsageRepository usages;
    private final ItemClient itemClient;
    private final ObjectMapper objectMapper;

    /** 차감보다 먼저 커밋한다. 돌려받은 번호로 차감, 완료, 환불을 이어간다. */
    public String start(Long memberId) {
        LocalDateTime now = LocalDateTime.now();
        return usages.save(MatchingTicketUsage.start(memberId, now, now.plusSeconds(MATCH_DEADLINE_SECONDS)))
                .getRequestId();
    }

    /** 실패하면 차감 여부를 알 수 없다. 호출한 쪽은 어떤 예외든 {@link #refund}를 불러야 한다. */
    public void deduct(Long memberId, String requestId, List<ItemConsumption> consumptions) {
        try {
            itemClient.useItems(memberId, requestId, consumptions);
        } catch (Exception e) {
            if (isNotEnoughItem(e)) {
                throw new BusinessException(MatchingErrorCode.NOT_ENOUGH_ITEM);
            }
            log.warn("이용권 차감 결과를 확인하지 못함. memberId={} requestId={}", memberId, requestId, e);
            throw new BusinessException(GeneralErrorCode.INTERNAL_SERVICE_UNAVAILABLE);
        }
    }

    /** 바로 환불한다. 실패해도 예외를 던지지 않고 스케줄러가 이어서 처리하게 둔다. */
    public void refund(Long memberId, String requestId) {
        try {
            // 이미 완료로 커밋됐으면 0이다. 커밋 응답만 유실된 매칭을 환불하지 않는다.
            if (usages.startRefund(requestId, LocalDateTime.now().plusSeconds(REFUND_LEASE_SECONDS)) == 1) {
                requestRefund(memberId, requestId, 0);
            }
        } catch (RuntimeException e) {
            log.error("환불 상태를 저장하지 못함. 기한이 지나면 스케줄러가 이어서 환불한다. memberId={} requestId={}",
                    memberId, requestId, e);
        }
    }

    /** 기한이 지난 건을 환불한다. 하나라도 실패하면 item-service 장애로 보고 이번 실행을 마친다. */
    public void refundOverdue() {
        for (MatchingTicketUsage usage : usages.findOverdue(LocalDateTime.now(), Limit.of(BATCH_SIZE))) {
            LocalDateTime now = LocalDateTime.now();
            if (usages.claimOverdue(usage.getRequestId(), now, now.plusSeconds(REFUND_LEASE_SECONDS)) == 1
                    && !requestRefund(usage.getMemberId(), usage.getRequestId(), usage.getRetryCount())) {
                return;
            }
        }
    }

    private boolean requestRefund(Long memberId, String requestId, int retryCount) {
        try {
            itemClient.refundUsage(memberId, requestId);
        } catch (Exception e) {
            long delaySeconds = retryDelaySeconds(retryCount);
            String error = e.getClass().getSimpleName() + ": " + e.getMessage();
            usages.scheduleRetry(requestId, LocalDateTime.now().plusSeconds(delaySeconds),
                    error.substring(0, Math.min(error.length(), 500)));
            // 장애가 이어지면 매초 남을 수 있어 스택은 남기지 않는다.
            log.warn("이용권 환불 재시도 예약. memberId={} requestId={} delaySeconds={} error={}",
                    memberId, requestId, delaySeconds, error);
            return false;
        }
        usages.markRefunded(requestId, LocalDateTime.now());
        return true;
    }

    // 1, 2, 4, 8, 16, 32, 60초. 이후에는 60초 간격으로 계속 시도한다.
    static long retryDelaySeconds(int retryCount) {
        return Math.min(60L, 1L << Math.min(retryCount, 6));
    }

    private boolean isNotEnoughItem(Exception e) {
        if (!(e instanceof FeignException feign)) {
            return false;
        }
        try {
            return NOT_ENOUGH_ITEM.equals(objectMapper.readTree(feign.contentUTF8()).path("code").asText());
        } catch (JsonProcessingException parseError) {
            return false;
        }
    }
}
