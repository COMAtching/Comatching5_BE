package com.comatching.gateway.filter;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;

import com.fasterxml.jackson.databind.ObjectMapper;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.test.scheduler.VirtualTimeScheduler;

class ServiceOperationFilterTest {
	private static final String CLOSED = """
		{"feature":"LOGIN","open":false,"message":"운영 종료","version":5}
		""";

	private MockServerWebExchange run(String path, String route, HttpStatus ownerResponse, String body,
		AtomicBoolean forwarded) {
		var client = WebClient.builder().exchangeFunction(request -> {
			assertThat(request.url().getPath()).isEqualTo("/api/public/operations/LOGIN");
			return Mono.just(ClientResponse.create(ownerResponse).header("Content-Type", "application/json").body(body).build());
		});
		var gate = new ServiceOperationFilter(client, "http://owner.invalid", new ObjectMapper());
		var exchange = MockServerWebExchange.from(MockServerHttpRequest.get(path));
		exchange.getAttributes().put(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR, Route.async()
			.id(route).uri("http://downstream.invalid").predicate(e -> true).build());
		gate.filter(exchange, next -> { forwarded.set(true); return Mono.empty(); }).block();
		return exchange;
	}

	@ParameterizedTest
	@ValueSource(strings = {"/api/auth/signup", "/oauth2/authorization/kakao", "/api/chat/rooms",
		"/api/items/roulette", "/api/matching", "/api/v1/shop/products", "/ws/chat/info", "/api/auth/password/code"})
	void closingServiceStopsPublicAndAuthenticatedMemberActions(String path) {
		var forwarded = new AtomicBoolean();
		var exchange = run(path, "member", HttpStatus.OK, CLOSED, forwarded);
		assertThat(forwarded).isFalse();
		assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
		assertThat(exchange.getResponse().getBodyAsString().block()).contains("FEATURE_CLOSED", "LOGIN");
	}

	@Test
	void operationalRoutesRetainTheirOwnAuthenticationEvenWhenTheOwnerIsUnavailable() {
		for (var route : new String[][]{{"/api/auth/login","user-service-public"},{"/api/auth/reissue","user-service-public"},
			{"/api/public/operations/stream","user-service-public"},{"/api/v1/admin/operations","admin-user-notice"},
			{"/ws/payment/info","item-service-payment-ws"}}) {
			var forwarded = new AtomicBoolean();
			run(route[0], route[1], HttpStatus.SERVICE_UNAVAILABLE, "", forwarded);
			assertThat(forwarded).isTrue();
		}
	}

	@Test
	void aCustomerRequestNeedsAnAffirmativeOpenState() {
		var forwarded = new AtomicBoolean();
		var unavailable = run("/api/chat/rooms", "chat-service", HttpStatus.SERVICE_UNAVAILABLE, "", forwarded);
		assertThat(unavailable.getResponse().getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
		assertThat(forwarded).isFalse();
		run("/api/chat/rooms", "chat-service", HttpStatus.OK, CLOSED.replace("false", "true"), forwarded);
		assertThat(forwarded).isTrue();
	}

	private static final String OPEN = CLOSED.replace("false", "true");

	private static ServiceOperationFilter gate(Supplier<Mono<ClientResponse>> owner) {
		return new ServiceOperationFilter(WebClient.builder().exchangeFunction(request -> Mono.defer(owner)),
			"http://owner.invalid", new ObjectMapper());
	}

	private static ClientResponse reply(HttpStatus status, String body) {
		return ClientResponse.create(status).header("Content-Type", "application/json").body(body).build();
	}

	private static HttpStatusCode request(ServiceOperationFilter gate) {
		return request(gate, "/api/chat/rooms");
	}

	/** 뒤의 서비스까지 전달된 요청만 200 이 된다. */
	private static HttpStatusCode request(ServiceOperationFilter gate, String path) {
		var exchange = MockServerWebExchange.from(MockServerHttpRequest.get(path));
		gate.filter(exchange, next -> {
			next.getResponse().setStatusCode(HttpStatus.OK);
			return Mono.empty();
		}).block();
		return exchange.getResponse().getStatusCode();
	}

	@Test
	void theStateIsReusedForOneSecondAndThenReadAgain() {
		var clock = VirtualTimeScheduler.getOrSet();
		try {
			var calls = new AtomicInteger();
			var body = new AtomicReference<>(OPEN);
			var gate = gate(() -> {
				calls.incrementAndGet();
				return Mono.just(reply(HttpStatus.OK, body.get()));
			});
			assertThat(request(gate)).isEqualTo(HttpStatus.OK);
			body.set(CLOSED);
			clock.advanceTimeBy(Duration.ofMillis(999));
			assertThat(request(gate, "/api/auth/signup")).isEqualTo(HttpStatus.OK);
			assertThat(calls).hasValue(1);

			clock.advanceTimeBy(Duration.ofMillis(1));
			assertThat(request(gate)).isEqualTo(HttpStatus.CONFLICT);
			assertThat(calls).hasValue(2);

			body.set(OPEN);
			clock.advanceTimeBy(Duration.ofMillis(999));
			assertThat(request(gate, "/api/auth/signup")).isEqualTo(HttpStatus.CONFLICT);
			assertThat(calls).hasValue(2);

			clock.advanceTimeBy(Duration.ofMillis(1));
			assertThat(request(gate)).isEqualTo(HttpStatus.OK);
			assertThat(calls).hasValue(3);
		} finally {
			VirtualTimeScheduler.reset();
		}
	}

	@Test
	void simultaneousRequestsShareOneReadEvenWhenTheFirstClientDisconnects() {
		var calls = new AtomicInteger();
		var pending = Sinks.<ClientResponse>one();
		var gate = gate(() -> {
			calls.incrementAndGet();
			return pending.asMono();
		});
		var forwarded = new AtomicInteger();
		var requests = IntStream.range(0, 50).mapToObj(i -> gate.filter(
			MockServerWebExchange.from(MockServerHttpRequest.get("/api/chat/rooms")),
			next -> { forwarded.incrementAndGet(); return Mono.empty(); }).subscribe()).toList();
		requests.get(0).dispose();
		pending.tryEmitValue(reply(HttpStatus.OK, OPEN)).orThrow();
		assertThat(calls).hasValue(1);
		assertThat(forwarded).hasValue(49);
	}

	@Test
	void failuresAreNeverReused() {
		var replies = new ArrayDeque<>(List.of(
			Mono.just(reply(HttpStatus.SERVICE_UNAVAILABLE, "")),
			Mono.<ClientResponse>error(new IllegalStateException("connection refused")),
			Mono.just(reply(HttpStatus.OK, "")),
			Mono.just(reply(HttpStatus.OK, OPEN.replace("LOGIN", "CHAT"))),
			Mono.just(reply(HttpStatus.OK, OPEN))));
		var gate = gate(replies::poll);
		for (int i = 0; i < 4; i++) assertThat(request(gate)).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
		assertThat(request(gate)).isEqualTo(HttpStatus.OK);
		assertThat(replies).isEmpty();
	}

	@Test
	void anExpiredOpenStateIsNotUsedWhenTheOwnerStopsAnswering() {
		var clock = VirtualTimeScheduler.getOrSet();
		try {
			var replies = new ArrayDeque<>(List.of(Mono.just(reply(HttpStatus.OK, OPEN)), Mono.<ClientResponse>never(),
				Mono.just(reply(HttpStatus.OK, OPEN))));
			var gate = gate(replies::poll);
			assertThat(request(gate)).isEqualTo(HttpStatus.OK);
			clock.advanceTimeBy(Duration.ofSeconds(1));

			var exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/chat/rooms"));
			gate.filter(exchange, next -> Mono.empty()).subscribe();
			clock.advanceTimeBy(Duration.ofMillis(1999));
			assertThat(exchange.getResponse().getStatusCode()).isNull();
			clock.advanceTimeBy(Duration.ofMillis(1));
			assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
			assertThat(request(gate)).isEqualTo(HttpStatus.OK);
		} finally {
			VirtualTimeScheduler.reset();
		}
	}
}
