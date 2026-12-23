package com.comatching.matching.infra.client;

import static org.assertj.core.api.Assertions.*;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cloud.openfeign.EnableFeignClients;
import org.springframework.cloud.openfeign.FeignAutoConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.comatching.common.domain.enums.ItemType;
import com.comatching.common.dto.item.ItemConsumption;
import com.sun.net.httpserver.HttpServer;

/** item-service 의 ItemUsageIT 가 받는 요청과 같은 모양으로 보내는지 실제 HTTP 로 확인한다. */
@SpringBootTest(classes = ItemClientTest.App.class, webEnvironment = SpringBootTest.WebEnvironment.NONE)
@DisplayName("item-service 차감·환불 요청 형식")
class ItemClientTest {

    private static final List<String> REQUESTS = Collections.synchronizedList(new ArrayList<>());
    private static final HttpServer SERVER;

    static {
        try {
            SERVER = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        SERVER.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            REQUESTS.add("%s %s member=%s %s".formatted(exchange.getRequestMethod(), exchange.getRequestURI(),
                    exchange.getRequestHeaders().getFirst("X-Member-Id"), body).trim());
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        SERVER.start();
    }

    @DynamicPropertySource
    static void serverUrl(DynamicPropertyRegistry registry) {
        registry.add("item-service.url", () -> "http://localhost:" + SERVER.getAddress().getPort());
    }

    @AfterAll
    static void stopServer() {
        SERVER.stop(0);
    }

    @SpringBootConfiguration
    @ImportAutoConfiguration({
            JacksonAutoConfiguration.class, HttpMessageConvertersAutoConfiguration.class, FeignAutoConfiguration.class})
    @EnableFeignClients(clients = ItemClient.class)
    static class App {
    }

    @Autowired ItemClient client;

    @Test
    @DisplayName("요청 번호는 경로로, 회원 번호는 헤더로 보낸다")
    void sendsRequestIdAndMember() {
        client.useItems(7L, "request-1", List.of(
                new ItemConsumption(ItemType.MATCHING_TICKET, 1), new ItemConsumption(ItemType.OPTION_TICKET, 2)));
        client.refundUsage(7L, "request-1");

        assertThat(REQUESTS).containsExactly(
                "POST /api/internal/items/usages/request-1 member=7 "
                        + "[{\"itemType\":\"MATCHING_TICKET\",\"quantity\":1},{\"itemType\":\"OPTION_TICKET\",\"quantity\":2}]",
                "POST /api/internal/items/usages/request-1/refund member=7");
    }
}
