package com.comatching.item.domain.usage;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.EnableAspectJAutoProxy;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.comatching.common.aop.AopForTransaction;
import com.comatching.common.aop.DistributedLockAspect;
import com.comatching.common.domain.enums.ItemType;
import com.comatching.common.dto.item.ItemConsumption;
import com.comatching.common.exception.handler.GlobalExceptionHandler;
import com.comatching.item.domain.item.entity.Item;
import com.comatching.item.domain.item.enums.ItemHistoryType;
import com.comatching.item.domain.item.repository.ItemRepository;
import com.comatching.item.domain.item.service.ItemHistoryService;
import com.comatching.item.domain.item.service.ItemHistoryServiceImpl;
import com.comatching.item.domain.item.service.ItemService;
import com.comatching.item.domain.item.service.ItemServiceImpl;
import com.comatching.item.infra.controller.ItemController;
import com.fasterxml.jackson.databind.ObjectMapper;

/** 운영에 적용할 SQL 로 만든 테이블과 실제 MySQL·Redis 락으로 확인한다. */
@Tag("integration")
@Testcontainers
@DirtiesContext
@DataJpaTest(properties = "spring.jpa.hibernate.ddl-auto=update")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ContextConfiguration(classes = ItemUsageIT.Beans.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@DisplayName("요청 번호로 한 번만 차감·환불")
class ItemUsageIT {
	private static final String BOTH = """
		[{"itemType":"MATCHING_TICKET","quantity":1},{"itemType":"OPTION_TICKET","quantity":2}]""";
	private static final AtomicLong MEMBERS = new AtomicLong(1000);

	@Container static final MySQLContainer<?> mysql = new MySQLContainer<>("mysql:8.0")
		.withDatabaseName("comatching_item").withInitScript("20261223_01_item_usage.sql");
	@Container static final GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

	@DynamicPropertySource
	static void db(DynamicPropertyRegistry p) {
		p.add("spring.datasource.url", mysql::getJdbcUrl);
		p.add("spring.datasource.username", mysql::getUsername);
		p.add("spring.datasource.password", mysql::getPassword);
	}

	@Configuration
	@EnableAspectJAutoProxy(proxyTargetClass = true)
	@EntityScan(basePackageClasses = {Item.class, ItemUsage.class})
	@EnableJpaRepositories(basePackageClasses = {ItemRepository.class, ItemUsageRepository.class})
	@Import({ItemUsageService.class, ItemUsageTransaction.class, ItemServiceImpl.class, ItemHistoryServiceImpl.class,
		AopForTransaction.class, DistributedLockAspect.class})
	static class Beans {
		@Bean(destroyMethod = "shutdown") RedissonClient redisClient() {
			var config = new Config();
			config.useSingleServer().setAddress("redis://" + redis.getHost() + ":" + redis.getMappedPort(6379));
			return Redisson.create(config);
		}
	}

	@Autowired ItemService items;
	@Autowired ItemUsageService usages;
	@Autowired ItemUsageTransaction transaction;
	@Autowired RedissonClient redisson;
	@Autowired ItemUsageRepository usageRepository;
	@Autowired ItemRepository itemRepository;
	@Autowired JdbcTemplate jdbc;
	@MockitoSpyBean ItemHistoryService histories;

	MockMvc mvc;
	long member;
	String request;

	@BeforeEach
	void setUp() {
		mvc = MockMvcBuilders.standaloneSetup(new ItemController(items, mock(ItemHistoryService.class), usages))
			.setControllerAdvice(new GlobalExceptionHandler(new ObjectMapper())).build();
		member = MEMBERS.incrementAndGet();
		request = UUID.randomUUID().toString();
	}

	@Test
	@DisplayName("여러 품목을 함께 차감하고, 같은 요청이 다시 와도 더 빼지 않는다")
	void deductsAllItemsOnce() throws Exception {
		give(3, 5);

		use(BOTH).andExpect(status().isOk());
		use(BOTH).andExpect(status().isOk());

		assertInventory(2, 3);
		assertThat(history("USE")).isEqualTo(2);
	}

	@Test
	@DisplayName("하나라도 부족하면 아무것도 빼지 않고, 이어진 환불도 지급하지 않는다")
	void deductsNothingWhenAnyItemIsShort() throws Exception {
		give(3, 1);

		use(BOTH).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("ITEM-001"));
		assertInventory(3, 1);
		assertThat(history("USE")).isZero();
		assertThat(usageRepository.existsById(request)).isFalse();

		refund().andExpect(status().isOk());
		assertInventory(3, 1);
		assertThat(history("REFUND")).isZero();
	}

	@Test
	@DisplayName("환불은 차감한 만큼 한 번만 되돌린다")
	void refundsOnce() throws Exception {
		give(1, 2);
		use(BOTH).andExpect(status().isOk());
		assertInventory(0, 0);

		refund().andExpect(status().isOk());
		refund().andExpect(status().isOk());

		assertInventory(1, 2);
		assertThat(history("REFUND")).isEqualTo(2);
		use(BOTH).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ITEM-009"));
		assertInventory(1, 2);
	}

	@Test
	@DisplayName("환불보다 늦게 도착한 차감은 거부한다")
	void rejectsDeductionThatArrivesAfterRefund() throws Exception {
		give(3, 5);

		refund().andExpect(status().isOk());
		use(BOTH).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ITEM-009"));

		assertInventory(3, 5);
	}

	@Test
	@DisplayName("다른 회원의 요청 번호로는 환불받을 수 없다")
	void rejectsOtherMembersRequest() throws Exception {
		give(3, 5);
		use(BOTH).andExpect(status().isOk());

		mvc.perform(post("/api/internal/items/usages/{id}/refund", request).header("X-Member-Id", member + 100_000))
			.andExpect(status().isBadRequest());

		assertInventory(2, 3);
	}

	@Test
	@DisplayName("빈 목록과 0 이하 수량은 거절한다")
	void rejectsInvalidItems() throws Exception {
		give(3, 5);

		use("[]").andExpect(status().isBadRequest());
		use("[{\"itemType\":\"MATCHING_TICKET\",\"quantity\":0}]").andExpect(status().isBadRequest());
		use("[{\"itemType\":\"MATCHING_TICKET\",\"quantity\":-5}]").andExpect(status().isBadRequest());

		assertInventory(3, 5);
	}

	@Test
	@DisplayName("차감과 환불이 동시에 여러 번 와도 최종 수량은 그대로다")
	void concurrentUseAndRefundLeaveInventoryUnchanged() throws Exception {
		give(10, 20);
		var executor = Executors.newFixedThreadPool(6);
		try {
			for (int round = 0; round < 5; round++) {
				String id = UUID.randomUUID().toString();
				List<Callable<Integer>> calls = new ArrayList<>();
				for (int i = 0; i < 3; i++) {
					calls.add(() -> perform("/api/internal/items/usages/" + id, BOTH));
					calls.add(() -> perform("/api/internal/items/usages/" + id + "/refund", ""));
				}
				for (var result : executor.invokeAll(calls, 20, TimeUnit.SECONDS)) {
					assertThat(result.get()).isIn(200, 409);
				}
				assertInventory(10, 20);
			}
		} finally {
			executor.shutdownNow();
		}
	}

	@Test
	@DisplayName("이전 버전이 쓰는 단건 차감 API 도 그대로 동작한다")
	void keepsLegacyEndpoint() throws Exception {
		give(3, 5);

		mvc.perform(post("/api/internal/items/use").header("X-Member-Id", member)
			.param("itemType", "OPTION_TICKET").param("count", "2")).andExpect(status().isOk());

		assertInventory(3, 3);
	}

	@Test
	@DisplayName("Redis 락이 유실돼 환불이 동시에 실행돼도 한 번만 지급한다")
	void refundsOnceEvenWithoutRedisLock() throws Exception {
		var executor = Executors.newFixedThreadPool(8);
		try {
			for (int round = 0; round < 10; round++) {
				setUp();
				give(1, 2);
				use(BOTH).andExpect(status().isOk());
				List<Callable<Void>> refunds = new ArrayList<>();
				for (int i = 0; i < 8; i++) {
					refunds.add(() -> {
						transaction.refund(member, request); // 락을 잡는 ItemUsageService 를 거치지 않는다
						return null;
					});
				}
				for (var result : executor.invokeAll(refunds, 20, TimeUnit.SECONDS)) {
					result.get();
				}
				assertInventory(1, 2);
			}
		} finally {
			executor.shutdownNow();
		}
	}

	@Test
	@DisplayName("기록이 하나도 없을 때 여러 회원이 동시에 차감해도 서로 막지 않는다")
	void differentMembersDoNotDeadlock() throws Exception {
		var executor = Executors.newFixedThreadPool(8);
		try {
			for (int round = 0; round < 10; round++) {
				usageRepository.deleteAllInBatch(); // 배포 직후처럼 모든 요청 번호가 같은 인덱스 구간에 들어간다
				List<Callable<Void>> calls = new ArrayList<>();
				for (int i = 0; i < 8; i++) {
					setUp();
					give(1, 2);
					long eachMember = member;
					calls.add(() -> {
						usages.use(eachMember, UUID.randomUUID().toString(),
							List.of(new ItemConsumption(ItemType.MATCHING_TICKET, 1)));
						return null;
					});
				}
				for (var result : executor.invokeAll(calls, 20, TimeUnit.SECONDS)) {
					result.get();
				}
				assertThat(usageRepository.count()).isEqualTo(8);
			}
		} finally {
			executor.shutdownNow();
		}
	}

	@Test
	@DisplayName("환불 도중 실패하면 아무것도 지급하지 않고, 다시 요청하면 차감한 만큼만 돌려준다")
	void refundIsAllOrNothing() throws Exception {
		give(1, 2);
		use(BOTH).andExpect(status().isOk());
		doThrow(new IllegalStateException("두 번째 품목 실패")).doCallRealMethod().when(histories)
			.saveHistory(eq(member), eq(ItemType.OPTION_TICKET), eq(ItemHistoryType.REFUND), anyInt(), any());

		assertThatThrownBy(() -> usages.refund(member, request)).hasMessage("두 번째 품목 실패");
		assertInventory(0, 0);
		assertThat(history("REFUND")).isZero();
		assertThat(usageRepository.findById(request).orElseThrow().getStatus()).isEqualTo(ItemUsageStatus.USED);

		usages.refund(member, request);
		assertInventory(1, 2);
	}

	@Test
	@DisplayName("차감은 요청한 품목만 잠가 다른 품목의 지급을 막지 않는다")
	void locksOnlyRequestedItems() throws Exception {
		give(3, 5);
		var executor = Executors.newSingleThreadExecutor();
		var optionLock = redisson.getLock("item:inventory:" + member + ":OPTION_TICKET");
		try {
			executor.submit(() -> optionLock.lock()).get(5, TimeUnit.SECONDS); // 주문 지급이 옵션권을 잡고 있는 상황

			use("[{\"itemType\":\"MATCHING_TICKET\",\"quantity\":1}]").andExpect(status().isOk());
			request = UUID.randomUUID().toString();
			use(BOTH).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("GEN-104"));

			assertInventory(2, 5);
		} finally {
			optionLock.forceUnlock();
			executor.shutdownNow();
		}
	}

	private int perform(String path, String body) throws Exception {
		return mvc.perform(post(path).header("X-Member-Id", member).contentType("application/json").content(body))
			.andReturn().getResponse().getStatus();
	}

	private ResultActions use(String body) throws Exception {
		return mvc.perform(post("/api/internal/items/usages/{id}", request).header("X-Member-Id", member)
			.contentType("application/json").content(body));
	}

	private ResultActions refund() throws Exception {
		return mvc.perform(post("/api/internal/items/usages/{id}/refund", request).header("X-Member-Id", member));
	}

	private void give(int matchingTickets, int optionTickets) {
		save(ItemType.MATCHING_TICKET, matchingTickets);
		save(ItemType.OPTION_TICKET, optionTickets);
	}

	private void save(ItemType type, int quantity) {
		itemRepository.save(Item.builder().memberId(member).itemType(type).quantity(quantity)
			.expiredAt(LocalDateTime.now().plusYears(1)).build());
	}

	private void assertInventory(long matchingTickets, long optionTickets) {
		assertThat(itemRepository.sumUsableQuantityByMemberIdAndItemType(member, ItemType.MATCHING_TICKET))
			.isEqualTo(matchingTickets);
		assertThat(itemRepository.sumUsableQuantityByMemberIdAndItemType(member, ItemType.OPTION_TICKET))
			.isEqualTo(optionTickets);
	}

	private long history(String type) {
		return jdbc.queryForObject("SELECT COUNT(*) FROM item_history WHERE member_id = ? AND history_type = ?",
			Long.class, member, type);
	}
}
