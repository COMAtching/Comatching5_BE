package com.comatching.matching.domain.ticket;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.concurrent.atomic.AtomicLong;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import io.micrometer.core.instrument.MeterRegistry;

@Component
public class MatchingTicketRefundScheduler {

    private final MatchingTicketService tickets;
    private final MatchingTicketUsageRepository usages;
    private final AtomicLong oldestWaitSeconds;

    public MatchingTicketRefundScheduler(
            MatchingTicketService tickets, MatchingTicketUsageRepository usages, MeterRegistry meters) {
        this.tickets = tickets;
        this.usages = usages;
        this.oldestWaitSeconds = meters.gauge("matching.ticket.refund.wait.seconds", new AtomicLong());
    }

    @Scheduled(fixedDelayString = "${matching.ticket.refund-poll-ms:1000}")
    public void refundOverdue() {
        tickets.refundOverdue();
    }

    // 가장 오래 기다린 환불의 대기 시간. alerts.yml 의 MatchingTicketRefundDelayed 가 읽는다.
    @Scheduled(fixedDelay = 15_000)
    public void measure() {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime since = usages.findOldestUnrefundedSince(now);
        oldestWaitSeconds.set(since == null ? 0 : Duration.between(since, now).toSeconds());
    }
}
