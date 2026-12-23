package com.comatching.matching.domain.ticket;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.BDDMockito.*;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.dao.DataAccessResourceFailureException;

import com.comatching.common.domain.enums.ItemType;
import com.comatching.common.dto.item.ItemConsumption;
import com.comatching.common.exception.BusinessException;
import com.comatching.common.exception.code.ErrorCode;
import com.comatching.common.exception.code.GeneralErrorCode;
import com.comatching.matching.global.exception.MatchingErrorCode;
import com.comatching.matching.infra.client.ItemClient;
import com.fasterxml.jackson.databind.ObjectMapper;

import feign.FeignException;
import feign.Request;

@DisplayName("이용권 차감 오류 구분")
class MatchingTicketServiceTest {

    private static final List<ItemConsumption> ITEMS = List.of(new ItemConsumption(ItemType.MATCHING_TICKET, 1));

    private final ItemClient itemClient = mock(ItemClient.class);
    private final MatchingTicketUsageRepository usages = mock(MatchingTicketUsageRepository.class);
    private final MatchingTicketService tickets =
            new MatchingTicketService(usages, itemClient, new ObjectMapper());

    @Test
    @DisplayName("item-service 가 수량 부족이라고 답한 경우에만 아이템 부족으로 알린다")
    void reportsShortageOnlyWhenItemServiceSaysSo() {
        failDeductWith(response(400, "{\"code\":\"ITEM-001\",\"status\":400}"));
        assertDeductFailsWith(MatchingErrorCode.NOT_ENOUGH_ITEM);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "400|{\"code\":\"GEN-104\"}", "404|{\"code\":\"GEN-007\"}", "409|{\"code\":\"ITEM-009\"}",
            "500|not json", "502|''"
    })
    @DisplayName("그 밖의 오류는 일시적인 장애로 알린다")
    void reportsOtherFailuresAsTemporary(int status, String body) {
        failDeductWith(response(status, body));
        assertDeductFailsWith(GeneralErrorCode.INTERNAL_SERVICE_UNAVAILABLE);
    }

    @Test
    @DisplayName("연결 실패도 일시적인 장애로 알린다")
    void reportsConnectionFailureAsTemporary() {
        failDeductWith(new IllegalStateException("connection refused"));
        assertDeductFailsWith(GeneralErrorCode.INTERNAL_SERVICE_UNAVAILABLE);
    }

    @Test
    @DisplayName("환불 시작을 기록하지 못해도 원래 매칭 오류를 가리지 않는다")
    void refundNeverThrows() {
        given(usages.startRefund(any(), any())).willThrow(new DataAccessResourceFailureException("db down"));

        assertThatCode(() -> tickets.refund(1L, "request")).doesNotThrowAnyException();
        verifyNoInteractions(itemClient);
    }

    @Test
    @DisplayName("환불 재시도 간격은 두 배씩 늘고 60초를 넘지 않는다")
    void retryDelayDoublesUpToOneMinute() {
        assertThat(IntStream.range(0, 9).mapToLong(MatchingTicketService::retryDelaySeconds))
                .containsExactly(1L, 2L, 4L, 8L, 16L, 32L, 60L, 60L, 60L);
        assertThat(MatchingTicketService.retryDelaySeconds(1_000)).isEqualTo(60);
    }

    private void failDeductWith(RuntimeException e) {
        willThrow(e).given(itemClient).useItems(1L, "request", ITEMS);
    }

    private void assertDeductFailsWith(ErrorCode errorCode) {
        assertThatThrownBy(() -> tickets.deduct(1L, "request", ITEMS))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(errorCode));
    }

    private FeignException response(int status, String body) {
        var request = Request.create(Request.HttpMethod.POST, "/", Map.of(), null, StandardCharsets.UTF_8, null);
        return FeignException.errorStatus("useItems", feign.Response.builder()
                .status(status).request(request).body(body, StandardCharsets.UTF_8).build());
    }
}
