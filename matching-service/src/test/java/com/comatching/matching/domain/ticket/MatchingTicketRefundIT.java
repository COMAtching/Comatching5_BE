package com.comatching.matching.domain.ticket;

import static com.comatching.matching.domain.ticket.MatchingTicketUsageStatus.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.BDDMockito.*;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.comatching.common.domain.enums.ContactFrequency;
import com.comatching.common.domain.enums.Gender;
import com.comatching.common.domain.enums.ItemType;
import com.comatching.common.dto.event.matching.MatchingSuccessEvent;
import com.comatching.common.dto.item.ItemConsumption;
import com.comatching.common.dto.member.ProfileResponse;
import com.comatching.common.exception.BusinessException;
import com.comatching.common.exception.code.GeneralErrorCode;
import com.comatching.common.operations.FeatureGate;
import com.comatching.matching.domain.component.MatchingItemPolicyImpl;
import com.comatching.matching.domain.component.MatchingProcessor;
import com.comatching.matching.domain.dto.MatchingRequest;
import com.comatching.matching.domain.entity.MatchingCandidate;
import com.comatching.matching.domain.entity.MatchingHistory;
import com.comatching.matching.domain.outbox.MatchingOutboxEvent;
import com.comatching.matching.domain.outbox.MatchingOutboxEventRepository;
import com.comatching.matching.domain.outbox.MatchingOutboxService;
import com.comatching.matching.domain.repository.history.MatchingHistoryRepository;
import com.comatching.matching.domain.service.MatchingResultRecorder;
import com.comatching.matching.domain.service.MatchingService;
import com.comatching.matching.domain.service.MatchingServiceImpl;
import com.comatching.matching.global.exception.MatchingErrorCode;
import com.comatching.matching.infra.client.ItemClient;
import com.comatching.matching.infra.client.MemberClient;
import com.comatching.matching.support.MySqlContainerSupport;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/** 실제 MySQL 의 커밋과 롤백으로 확인한다. 외부 서비스만 가짜다. 스케줄러는 직접 호출한다. */
@DataJpaTest(properties = "spring.jpa.show-sql=false")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ContextConfiguration(classes = MatchingTicketRefundIT.Config.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Tag("integration")
@DisplayName("매칭 실패·서버 종료 시 이용권 환불")
class MatchingTicketRefundIT extends MySqlContainerSupport {

    private static final MatchingRequest REQUEST = new MatchingRequest(null, null, null, null, true, null);

    @Autowired MatchingService matching;
    @Autowired MatchingTicketService tickets;
    @Autowired MatchingResultRecorder recorder;
    @Autowired MatchingTicketUsageRepository usages;
    @Autowired MatchingHistoryRepository histories;
    @Autowired MatchingOutboxEventRepository outbox;
    @Autowired JdbcTemplate jdbc;

    @MockitoBean ItemClient itemClient;
    @MockitoBean MemberClient memberClient;
    @MockitoBean MatchingProcessor processor;
    @MockitoBean FeatureGate features;
    @MockitoBean RedissonClient redis;
    @MockitoSpyBean MatchingOutboxService outboxService;

    @BeforeEach
    void setUp() throws InterruptedException {
        usages.deleteAllInBatch();
        outbox.deleteAllInBatch();
        histories.deleteAllInBatch();
        RLock lock = mock(RLock.class);
        given(lock.tryLock(anyLong(), any())).willReturn(true);
        given(redis.getLock(anyString())).willReturn(lock);
        given(memberClient.getProfile(anyLong())).willAnswer(call -> ProfileResponse.builder()
                .memberId(call.getArgument(0)).gender(Gender.MALE).birthDate(LocalDate.of(2000, 1, 1))
                .isMatchable(true).build());
        given(processor.process(any(), any(), any())).willReturn(candidate(2L));
    }

    @Test
    @DisplayName("성공하면 이력, 이벤트, 사용 완료가 함께 남고 스케줄러가 환불하지 않는다")
    void successIsNeverRefunded() {
        matching.match(1L, REQUEST);

        assertThat(only().getStatus()).isEqualTo(COMPLETED);
        assertThat(histories.count()).isEqualTo(1);
        assertThat(outbox.count()).isEqualTo(1);
        makeOverdue();
        tickets.refundOverdue();
        tickets.refund(1L, only().getRequestId());
        verify(itemClient, never()).refundUsage(any(), any());
        assertThat(only().getStatus()).isEqualTo(COMPLETED);
    }

    @Test
    @DisplayName("차감을 요청하기 전에 진행 기록이 커밋되어 있다")
    void usageIsCommittedBeforeDeduction() {
        willAnswer(call -> {
            // 트랜잭션 밖이므로 아래 조회는 커밋된 행만 읽는다.
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(only().getStatus()).isEqualTo(IN_PROGRESS);
            assertThat(only().getRequestId()).isEqualTo(call.getArgument(1));
            return null;
        }).given(itemClient).useItems(any(), any(), any());

        matching.match(1L, REQUEST);

        // sameMajorOption 이 켜진 요청이라 매칭권과 옵션권을 한 번에 요청한다.
        verify(itemClient).useItems(1L, only().getRequestId(), List.of(
                new ItemConsumption(ItemType.MATCHING_TICKET, 1), new ItemConsumption(ItemType.OPTION_TICKET, 1)));
    }

    @Test
    @DisplayName("유료 옵션이 없으면 매칭권 한 장만 차감하고 완료한다")
    void basicMatchUsesOnlyOneMatchingTicket() {
        matching.match(1L, new MatchingRequest(null, "IS", null, null, false, null));

        verify(itemClient).useItems(1L, only().getRequestId(), List.of(new ItemConsumption(ItemType.MATCHING_TICKET, 1)));
        verify(itemClient, never()).refundUsage(any(), any());
        assertThat(only().getStatus()).isEqualTo(COMPLETED);
    }

    @Test
    @DisplayName("같은 회원의 매칭도 요청마다 따로 차감하고, 실패한 요청만 환불한다")
    void eachMatchOfSameMemberIsIndependent() {
        given(processor.process(any(), any(), any())).willReturn(candidate(2L))
                .willThrow(new BusinessException(MatchingErrorCode.NO_MATCHING_CANDIDATE));

        matching.match(1L, REQUEST);
        assertMatchFailsWith(MatchingErrorCode.NO_MATCHING_CANDIDATE);

        var deducted = ArgumentCaptor.forClass(String.class);
        verify(itemClient, times(2)).useItems(eq(1L), deducted.capture(), any());
        String completed = deducted.getAllValues().get(0);
        String refunded = deducted.getAllValues().get(1);
        assertThat(usages.findById(completed).orElseThrow().getStatus()).isEqualTo(COMPLETED);
        assertThat(usages.findById(refunded).orElseThrow().getStatus()).isEqualTo(REFUNDED);
        verify(itemClient).refundUsage(any(), any());
        verify(itemClient).refundUsage(1L, refunded);
    }

    @Test
    @DisplayName("맞는 상대가 없으면 차감한 번호로 바로 환불한다")
    void refundsImmediately() {
        given(processor.process(any(), any(), any()))
                .willThrow(new BusinessException(MatchingErrorCode.NO_MATCHING_CANDIDATE));

        assertMatchFailsWith(MatchingErrorCode.NO_MATCHING_CANDIDATE);

        var deducted = ArgumentCaptor.forClass(String.class);
        verify(itemClient).useItems(eq(1L), deducted.capture(), any());
        verify(itemClient).refundUsage(1L, deducted.getValue());
        assertThat(only().getStatus()).isEqualTo(REFUNDED);
    }

    @Test
    @DisplayName("나이 제한에 맞는 후보가 없으면 매칭권과 옵션권을 같은 요청 번호로 한 번만 환불한다")
    void shouldRefundAndThrowWhenNoCandidateByAgeLimit() {
        var request = new MatchingRequest(null, null, null, null, false, null, 22, 24);
        given(processor.process(eq(1L), any(), eq(request)))
                .willThrow(new BusinessException(MatchingErrorCode.NO_MATCHING_CANDIDATE));

        assertThatThrownBy(() -> matching.match(1L, request))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(MatchingErrorCode.NO_MATCHING_CANDIDATE));

        var usage = only();
        var calls = inOrder(itemClient);
        calls.verify(itemClient).useItems(1L, usage.getRequestId(), List.of(
                new ItemConsumption(ItemType.MATCHING_TICKET, 1), new ItemConsumption(ItemType.OPTION_TICKET, 1)));
        calls.verify(itemClient).refundUsage(1L, usage.getRequestId());
        verifyNoMoreInteractions(itemClient);
        assertThat(usage.getStatus()).isEqualTo(REFUNDED);
    }

    @Test
    @DisplayName("환불도 실패하면 원래 오류를 돌려주고, item-service 가 살아나면 스케줄러가 환불한다")
    void schedulerRefundsAfterItemServiceRecovers() {
        given(processor.process(any(), any(), any()))
                .willThrow(new BusinessException(MatchingErrorCode.NO_MATCHING_CANDIDATE));
        willThrow(new IllegalStateException("item-service down")).given(itemClient).refundUsage(any(), any());

        LocalDateTime before = LocalDateTime.now();
        assertMatchFailsWith(MatchingErrorCode.NO_MATCHING_CANDIDATE);

        assertThat(only().getStatus()).isEqualTo(REFUND_PENDING);
        assertThat(only().getRetryCount()).isEqualTo(1);
        assertThat(only().getLastError()).contains("item-service down");
        assertThat(only().getNextAttemptAt()).isBetween(before.plusSeconds(1), LocalDateTime.now().plusSeconds(1));

        makeOverdue();
        before = LocalDateTime.now();
        tickets.refundOverdue();
        assertThat(only().getStatus()).isEqualTo(REFUND_PENDING);
        assertThat(only().getRetryCount()).isEqualTo(2);
        assertThat(only().getNextAttemptAt()).isBetween(before.plusSeconds(2), LocalDateTime.now().plusSeconds(2));

        willDoNothing().given(itemClient).refundUsage(any(), any());
        makeOverdue();
        tickets.refundOverdue();
        assertThat(only().getStatus()).isEqualTo(REFUNDED);
        assertThat(only().getLastError()).isNull();
        verify(itemClient, times(3)).refundUsage(1L, only().getRequestId());
    }

    @Test
    @DisplayName("차감 응답을 받지 못해도 차감됐을 수 있으므로 환불한다")
    void refundsWhenDeductionResultIsUnknown() {
        willThrow(new IllegalStateException("read timed out")).given(itemClient).useItems(any(), any(), any());

        assertMatchFailsWith(GeneralErrorCode.INTERNAL_SERVICE_UNAVAILABLE);

        verify(itemClient).refundUsage(1L, only().getRequestId());
        assertThat(only().getStatus()).isEqualTo(REFUNDED);
    }

    @Test
    @DisplayName("처리 중 서버가 종료된 매칭은 기한이 지난 뒤에만 환불한다")
    void refundsAbandonedMatchAfterDeadline() {
        String requestId = tickets.start(1L);
        LocalDateTime deadline = only().getNextAttemptAt();
        assertThat(deadline).isEqualTo(only().getCreatedAt().plusSeconds(60));
        assertThat(usages.findOverdue(deadline.minusNanos(1_000), Limit.of(10))).isEmpty();
        assertThat(usages.findOverdue(deadline, Limit.of(10))).hasSize(1);

        tickets.refundOverdue();
        verify(itemClient, never()).refundUsage(any(), any());

        makeOverdue();
        tickets.refundOverdue();
        verify(itemClient).refundUsage(1L, requestId);
        assertThat(only().getStatus()).isEqualTo(REFUNDED);
    }

    @Test
    @DisplayName("환불을 시작한 매칭은 뒤늦게 끝나도 결과를 저장하지 않는다")
    void refundingMatchCannotComplete() {
        String requestId = tickets.start(1L);
        willAnswer(call -> {
            // 환불 요청이 나가 있는 동안 원래 매칭이 끝난 상황
            assertThat(only().getStatus()).isEqualTo(REFUND_PENDING);
            // 여기서 서버가 종료돼도 30초 뒤에는 다시 환불을 시도한다
            assertThat(only().getNextAttemptAt())
                    .isBetween(LocalDateTime.now().plusSeconds(20), LocalDateTime.now().plusSeconds(30));
            assertThatThrownBy(() -> recorder.record(requestId, 1L, 2L, REQUEST))
                    .isInstanceOf(IllegalStateException.class);
            return null;
        }).given(itemClient).refundUsage(1L, requestId);
        makeOverdue();
        tickets.refundOverdue();

        assertThat(only().getStatus()).isEqualTo(REFUNDED);
        assertThatThrownBy(() -> recorder.record(requestId, 1L, 2L, REQUEST))
                .isInstanceOf(IllegalStateException.class);
        assertThat(histories.count()).isZero();
        assertThat(outbox.count()).isZero();
    }

    @Test
    @DisplayName("스케줄러가 조회한 뒤에 완료된 매칭은 환불하지 않는다")
    void doesNotRefundMatchCompletedAfterLookup() {
        String first = tickets.start(1L);
        String second = tickets.start(5L);
        makeOverdue();
        jdbc.update("UPDATE matching_ticket_usage SET next_attempt_at = ? WHERE request_id = ?",
                LocalDateTime.now().minusMinutes(1), first);
        willAnswer(call -> { // 두 건을 함께 조회한 뒤 첫 번째를 환불하는 사이에 두 번째 매칭이 끝난다
            recorder.record(second, 5L, 2L, REQUEST);
            return null;
        }).given(itemClient).refundUsage(1L, first);

        tickets.refundOverdue();

        verify(itemClient).refundUsage(1L, first);
        verify(itemClient, never()).refundUsage(5L, second);
        assertThat(usages.findById(second).orElseThrow().getStatus()).isEqualTo(COMPLETED);
    }

    @Test
    @DisplayName("이벤트 저장이 실패하면 이력과 사용 완료도 남기지 않고 환불한다")
    void refundsWhenOutboxFails() {
        willThrow(new IllegalStateException("outbox down")).given(AopTestUtils.<MatchingOutboxService>getTargetObject(outboxService)).enqueue(any());

        assertThatThrownBy(() -> matching.match(1L, REQUEST)).hasMessage("outbox down");

        assertThat(histories.count()).isZero();
        assertThat(outbox.count()).isZero();
        verify(itemClient).refundUsage(1L, only().getRequestId());
        assertThat(only().getStatus()).isEqualTo(REFUNDED);
    }

    @Test
    @DisplayName("끝난 기록이 많아도 환불할 건을 찾는다")
    void finishedUsagesDoNotHideOverdueOnes() {
        for (int i = 0; i < 10; i++) {
            tickets.start(100L + i);
        }
        jdbc.update("UPDATE matching_ticket_usage SET status = 'COMPLETED', next_attempt_at = ?",
                LocalDateTime.now().minusDays(1));
        String requestId = tickets.start(1L);
        jdbc.update("UPDATE matching_ticket_usage SET next_attempt_at = ? WHERE request_id = ?",
                LocalDateTime.now().minusSeconds(1), requestId);

        tickets.refundOverdue();

        verify(itemClient).refundUsage(1L, requestId);
    }

    @Test
    @DisplayName("상대가 겹쳐 첫 저장이 실패해도 다음 상대와 매칭되고 이용권은 한 번만 쓴다")
    void retriesPairConflictInNewTransaction() throws Exception {
        histories.save(MatchingHistory.builder().memberId(2L).partnerId(1L).build());
        given(processor.process(any(), any(), any())).willReturn(candidate(2L), candidate(3L));

        assertThat(matching.match(1L, REQUEST).memberId()).isEqualTo(3L);

        assertThat(histories.findAll()).extracting(MatchingHistory::getPairKey)
                .containsExactlyInAnyOrder("1:2", "1:3"); // 이미 저장된 값과 같아야 하므로 형식을 고정한다
        Long matchingId = histories.findAll().stream()
                .filter(history -> history.getPartnerId().equals(3L)).findFirst().orElseThrow().getId();
        assertThat(outbox.findAll()).singleElement().satisfies(event ->
                assertThat(new ObjectMapper().readValue(event.getPayload(), MatchingSuccessEvent.class))
                        .isEqualTo(new MatchingSuccessEvent(matchingId, 1L, 3L)));
        assertThat(only().getStatus()).isEqualTo(COMPLETED);
        verify(itemClient, times(1)).useItems(any(), any(), any());
        verify(itemClient, never()).refundUsage(any(), any());
    }

    @Test
    @DisplayName("겹치는 상대만 나오면 이력 없이 환불한다")
    void refundsWhenEveryAttemptConflicts() {
        histories.save(MatchingHistory.builder().memberId(2L).partnerId(1L).build());

        assertMatchFailsWith(MatchingErrorCode.NO_MATCHING_CANDIDATE);

        assertThat(histories.count()).isEqualTo(1);
        assertThat(outbox.count()).isZero();
        assertThat(only().getStatus()).isEqualTo(REFUNDED);
    }

    @Test
    @DisplayName("환불이 실패하면 그 실행은 멈추고, 실패한 건이 다른 회원의 환불을 계속 막지 않는다")
    void failedRefundDoesNotBlockOthers() {
        String first = tickets.start(1L);
        String second = tickets.start(5L);
        jdbc.update("UPDATE matching_ticket_usage SET next_attempt_at = ? WHERE request_id = ?",
                LocalDateTime.now().minusMinutes(2), first);
        jdbc.update("UPDATE matching_ticket_usage SET next_attempt_at = ? WHERE request_id = ?",
                LocalDateTime.now().minusMinutes(1), second);
        willThrow(new IllegalStateException("rejected")).given(itemClient).refundUsage(1L, first);

        tickets.refundOverdue();
        verify(itemClient, never()).refundUsage(5L, second);

        tickets.refundOverdue();
        verify(itemClient).refundUsage(5L, second);
        assertThat(usages.findById(second).orElseThrow().getStatus()).isEqualTo(REFUNDED);
        assertThat(usages.findById(first).orElseThrow().getStatus()).isEqualTo(REFUND_PENDING);
    }

    @Test
    @DisplayName("한 건을 두 번 가져가지 못한다")
    void overdueUsageIsClaimedOnce() {
        String requestId = tickets.start(1L);
        makeOverdue();
        LocalDateTime now = LocalDateTime.now();

        assertThat(usages.claimOverdue(requestId, now, now.plusSeconds(30))).isEqualTo(1);
        assertThat(usages.claimOverdue(requestId, now, now.plusSeconds(30))).isZero();
        // 가져간 쪽이 끝내지 못한 채 기한이 지나면 다시 가져간다
        assertThat(usages.claimOverdue(requestId, now.plusSeconds(31), now.plusSeconds(61))).isEqualTo(1);
    }

    @Test
    @DisplayName("환불 대기 시간을 지표로 내보내고, 끝나면 0으로 돌린다")
    void exposesRefundWaitTime() {
        var meters = new SimpleMeterRegistry();
        var scheduler = new MatchingTicketRefundScheduler(tickets, usages, meters);
        String requestId = tickets.start(1L);
        jdbc.update("UPDATE matching_ticket_usage SET created_at = ?", LocalDateTime.now().minusMinutes(20));

        scheduler.measure(); // 기한 전인 매칭은 세지 않는다
        assertThat(meters.get("matching.ticket.refund.wait.seconds").gauge().value()).isZero();

        makeOverdue(); // 스케줄러가 아직 가져가지 못한 건
        scheduler.measure();
        assertThat(meters.get("matching.ticket.refund.wait.seconds").gauge().value()).isBetween(1200.0, 1260.0);

        jdbc.update("UPDATE matching_ticket_usage SET status = 'REFUND_PENDING', next_attempt_at = ?",
                LocalDateTime.now().plusMinutes(1)); // 다음 재시도를 기다리는 건
        scheduler.measure();
        assertThat(meters.get("matching.ticket.refund.wait.seconds").gauge().value()).isBetween(1200.0, 1260.0);

        makeOverdue();
        scheduler.refundOverdue();
        scheduler.measure();
        verify(itemClient).refundUsage(1L, requestId);
        assertThat(meters.get("matching.ticket.refund.wait.seconds").gauge().value()).isZero();
    }

    private MatchingTicketUsage only() {
        assertThat(usages.count()).isEqualTo(1);
        return usages.findAll().get(0);
    }

    private void makeOverdue() {
        jdbc.update("UPDATE matching_ticket_usage SET next_attempt_at = ?", LocalDateTime.now().minusSeconds(1));
    }

    private void assertMatchFailsWith(com.comatching.common.exception.code.ErrorCode errorCode) {
        assertThatThrownBy(() -> matching.match(1L, REQUEST))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(errorCode));
    }

    private static MatchingCandidate candidate(Long memberId) {
        return MatchingCandidate.create(memberId, memberId, Gender.FEMALE, "ENFP", "디자인학과",
                ContactFrequency.FREQUENT, List.of(), LocalDate.of(2000, 1, 1), true);
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration
    @EntityScan(basePackageClasses = {MatchingHistory.class, MatchingOutboxEvent.class, MatchingTicketUsage.class})
    @EnableJpaRepositories(basePackageClasses = {
            MatchingHistoryRepository.class, MatchingOutboxEventRepository.class, MatchingTicketUsageRepository.class})
    @Import({MatchingServiceImpl.class, MatchingResultRecorder.class, MatchingTicketService.class,
            MatchingOutboxService.class, MatchingItemPolicyImpl.class})
    static class Config {
        @Bean ObjectMapper objectMapper() {
            return new ObjectMapper();
        }
    }
}
