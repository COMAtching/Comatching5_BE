package com.comatching.matching.domain.ticket;

import static org.mockito.Mockito.*;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.scheduling.annotation.EnableScheduling;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

@DisplayName("환불 스케줄러 자동 실행")
class MatchingTicketRefundSchedulerTest {

    @Test
    @DisplayName("직접 부르지 않아도 환불과 대기 시간 측정이 실행된다")
    void runsAutomatically() {
        MatchingTicketService tickets = mock(MatchingTicketService.class);
        MatchingTicketUsageRepository usages = mock(MatchingTicketUsageRepository.class);
        new ApplicationContextRunner()
                .withPropertyValues("matching.ticket.refund-poll-ms=10")
                .withBean(MatchingTicketService.class, () -> tickets)
                .withBean(MatchingTicketUsageRepository.class, () -> usages)
                .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
                .withUserConfiguration(Scheduling.class)
                .run(context -> {
                    verify(tickets, timeout(5_000).atLeast(2)).refundOverdue();
                    verify(usages, timeout(5_000).atLeastOnce()).findOldestUnrefundedSince(any());
                });
    }

    @Configuration
    @EnableScheduling
    @Import(MatchingTicketRefundScheduler.class)
    static class Scheduling {
    }
}
