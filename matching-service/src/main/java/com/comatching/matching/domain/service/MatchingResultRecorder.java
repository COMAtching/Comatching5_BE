package com.comatching.matching.domain.service;

import java.time.LocalDateTime;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.comatching.common.dto.event.matching.MatchingSuccessEvent;
import com.comatching.matching.domain.dto.MatchingRequest;
import com.comatching.matching.domain.entity.MatchingCondition;
import com.comatching.matching.domain.entity.MatchingHistory;
import com.comatching.matching.domain.outbox.MatchingOutboxService;
import com.comatching.matching.domain.repository.history.MatchingHistoryRepository;
import com.comatching.matching.domain.ticket.MatchingTicketUsageRepository;

import lombok.RequiredArgsConstructor;

/**
 * 매칭 이력, 이벤트, 이용권 사용 완료를 한 트랜잭션으로 저장한다.
 * 별도 빈이라 반환 시점에 커밋까지 끝난다. 커밋이 실패해도 호출한 쪽이 예외를 받아 환불할 수 있고,
 * 상대가 겹쳐 실패한 시도가 다음 시도의 트랜잭션을 망치지 않는다.
 */
@Component
@RequiredArgsConstructor
public class MatchingResultRecorder {

    private final MatchingTicketUsageRepository ticketUsages;
    private final MatchingHistoryRepository historyRepository;
    private final MatchingOutboxService matchingOutboxService;

    @Transactional
    public void record(String ticketRequestId, Long memberId, Long partnerId, MatchingRequest request) {
        if (ticketUsages.complete(ticketRequestId, LocalDateTime.now()) == 0) {
            throw new IllegalStateException("이용권이 이미 환불 처리된 매칭. requestId=" + ticketRequestId);
        }

        MatchingCondition condition = MatchingCondition.builder()
                .ageOption(request.ageOption())
                .minAgeOffset(request.minAgeOffset())
                .maxAgeOffset(request.maxAgeOffset())
                .contactFrequency(request.contactFrequency())
                .hobbyOption(request.hobbyOption())
                .mbtiOption(request.mbtiOption())
                .sameMajorOption(request.sameMajorOption())
                .importantOption(request.importantOption())
                .build();

        MatchingHistory savedHistory = historyRepository.save(MatchingHistory.builder()
                .memberId(memberId)
                .partnerId(partnerId)
                .condition(condition)
                .build());

        matchingOutboxService.enqueue(MatchingSuccessEvent.builder()
                .matchingId(savedHistory.getId())
                .initiatorUserId(memberId)
                .targetUserId(partnerId)
                .build());
    }
}
