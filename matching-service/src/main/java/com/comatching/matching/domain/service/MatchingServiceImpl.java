package com.comatching.matching.domain.service;

import com.comatching.common.operations.Feature;
import com.comatching.common.operations.FeatureGate;

import com.comatching.common.dto.member.ProfileResponse;
import com.comatching.common.exception.BusinessException;
import com.comatching.common.exception.code.GeneralErrorCode;
import com.comatching.matching.domain.component.MatchingItemPolicy;
import com.comatching.matching.domain.component.MatchingProcessor;
import com.comatching.matching.domain.dto.MatchingRequest;
import com.comatching.matching.domain.dto.MatchingResponse;
import com.comatching.matching.domain.entity.MatchingCandidate;
import com.comatching.matching.domain.ticket.MatchingTicketService;
import com.comatching.matching.global.exception.MatchingErrorCode;
import com.comatching.matching.infra.client.MemberClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import java.util.concurrent.TimeUnit;

@Slf4j
@Service
@RequiredArgsConstructor
public class MatchingServiceImpl implements MatchingService {
    private final FeatureGate features;

    private static final int MAX_ALLOWED_AGE = 27;
    private static final int MAX_MATCHING_ATTEMPTS = 2;
    private static final long LOCK_WAIT_SECONDS = 5;
    private static final String PAIR_KEY_CONSTRAINT = "uk_history_pair_key";

    private final MemberClient memberClient;
    private final MatchingTicketService tickets;
    private final MatchingItemPolicy matchingItemPolicy;
    private final MatchingProcessor matchingProcessor;
    private final MatchingResultRecorder resultRecorder;
    private final RedissonClient redis;

    @Override
    public MatchingResponse match(Long memberId, MatchingRequest request) {
        request.validateMbtiPreference();

        // @DistributedLock 은 트랜잭션까지 열어 외부 호출 내내 DB 커넥션을 잡고, 커밋 실패를
        // 환불할 수 없게 만든다. 그래서 락만 직접 잡는다. 임대 시간을 주지 않으면 처리 중에 자동 연장된다.
        RLock lock = redis.getLock("MATCHING_REQUEST:" + memberId);
        try {
            if (!lock.tryLock(LOCK_WAIT_SECONDS, TimeUnit.SECONDS)) {
                throw new BusinessException(GeneralErrorCode.TOO_MANY_REQUEST);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BusinessException(GeneralErrorCode.INTERNAL_SERVICE_UNAVAILABLE);
        }
        try {
            return matchWithTicket(memberId, request);
        } finally {
            unlock(lock);
        }
    }

    private MatchingResponse matchWithTicket(Long memberId, MatchingRequest request) {
        // 락을 기다리는 사이 운영자가 매칭을 종료했을 수 있으므로 락을 잡은 뒤에 확인한다.
        features.requireOpen(Feature.MATCHING);
        ProfileResponse myProfile = memberClient.getProfile(memberId);
        validateAgeLimitRequest(request);

        String ticketRequestId = tickets.start(memberId);
        try {
            tickets.deduct(memberId, ticketRequestId, matchingItemPolicy.determine(request));
            return matchWithPairConflictRetry(memberId, myProfile, request, ticketRequestId);
        } catch (Exception e) {
            tickets.refund(memberId, ticketRequestId);
            throw e;
        }
    }

    private void unlock(RLock lock) {
        try {
            lock.unlock();
        } catch (RuntimeException e) {
            // 결과는 이미 정해졌다. 락은 임대 시간이 지나면 풀린다.
            log.error("매칭 락 해제 실패. key={}", lock.getName(), e);
        }
    }

    private MatchingResponse matchWithPairConflictRetry(
            Long memberId, ProfileResponse myProfile, MatchingRequest request, String ticketRequestId) {
        for (int attempt = 1; attempt <= MAX_MATCHING_ATTEMPTS; attempt++) {
            MatchingCandidate matchedCandidate = matchingProcessor.process(memberId, myProfile, request);
            ProfileResponse partnerProfile = memberClient.getProfile(matchedCandidate.getMemberId());
            // 후보 삭제 이벤트가 늦어져도 탈퇴 시 비활성화된 실제 프로필은 매칭하지 않는다.
            if (!partnerProfile.isMatchable()) {
                throw new BusinessException(MatchingErrorCode.NO_MATCHING_CANDIDATE);
            }

            try {
                resultRecorder.record(ticketRequestId, memberId, matchedCandidate.getMemberId(), request);
                return MatchingResponse.of(matchedCandidate, partnerProfile);
            } catch (DataIntegrityViolationException e) {
                if (!isPairKeyConflict(e)) {
                    throw e;
                }
                if (attempt == MAX_MATCHING_ATTEMPTS) {
                    throw new BusinessException(MatchingErrorCode.NO_MATCHING_CANDIDATE);
                }
                log.warn(
                        "Pair matching conflict detected. retrying matching once. memberId={}, partnerId={}, attempt={}",
                        memberId,
                        matchedCandidate.getMemberId(),
                        attempt
                );
            }
        }

        throw new BusinessException(GeneralErrorCode.INTERNAL_SERVER_ERROR);
    }

    private boolean isPairKeyConflict(DataIntegrityViolationException e) {
        String message = e.getMostSpecificCause() != null
                ? e.getMostSpecificCause().getMessage()
                : e.getMessage();
        return message != null && message.toLowerCase().contains(PAIR_KEY_CONSTRAINT);
    }

    private void validateAgeLimitRequest(MatchingRequest request) {
        if (!request.hasAgeLimit()) {
            return;
        }

        if (!request.hasCompleteAgeLimit()) {
            throw new BusinessException(MatchingErrorCode.INVALID_AGE_LIMIT_OPTION);
        }

        int minAge = request.minAgeLimit();
        int maxAge = Math.min(MAX_ALLOWED_AGE, request.maxAgeLimit());
        if (minAge < 0 || maxAge < 0 || minAge > maxAge) {
            throw new BusinessException(MatchingErrorCode.INVALID_AGE_LIMIT_OPTION);
        }
    }
}
