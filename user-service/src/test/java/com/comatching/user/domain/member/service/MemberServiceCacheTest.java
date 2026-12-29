package com.comatching.user.domain.member.service;

import jakarta.persistence.EntityManager;
import com.comatching.user.domain.auth.service.LoginSessionStore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.transaction.TransactionAutoConfiguration;
import org.springframework.cache.CacheManager;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit.jupiter.SpringExtension;
import org.springframework.transaction.PlatformTransactionManager;

import com.comatching.common.domain.enums.MemberRole;
import com.comatching.common.domain.enums.MemberStatus;
import com.comatching.user.domain.event.UserEventPublisher;
import com.comatching.user.domain.member.repository.MemberRepository;
import com.comatching.user.global.config.CacheConfig;
import com.comatching.user.global.config.ProfileImageProperties;

@ExtendWith(SpringExtension.class)
@ContextConfiguration(classes = MemberServiceCacheTest.TestConfig.class)
@DisplayName("참여자 수 캐시 테스트")
class MemberServiceCacheTest {

	@Autowired
	private MemberService memberService;

	@Autowired
	private MemberRepository memberRepository;

	@Autowired
	private PlatformTransactionManager transactionManager;

	@Autowired
	private CacheManager cacheManager;

	@BeforeEach
	void setUp() {
		cacheManager.getCache(CacheConfig.PARTICIPANT_COUNT).clear();
		reset(memberRepository, transactionManager);
	}

	@Test
	@DisplayName("TTL 안에서는 반복 조회해도 COUNT 쿼리는 한 번만 나간다")
	void shouldHitDatabaseOnlyOnceWithinTtl() {
		// given
		given(memberRepository.countByRoleAndStatus(MemberRole.ROLE_USER, MemberStatus.ACTIVE)).willReturn(50000L);

		// when
		long first = memberService.getActiveUserCount();
		long second = memberService.getActiveUserCount();
		long third = memberService.getActiveUserCount();

		// then
		assertThat(first).isEqualTo(50000L);
		assertThat(second).isEqualTo(50000L);
		assertThat(third).isEqualTo(50000L);
		then(memberRepository).should(times(1)).countByRoleAndStatus(MemberRole.ROLE_USER, MemberStatus.ACTIVE);
	}

	@Test
	@DisplayName("값이 없을 때 50개 요청이 동시에 와도 COUNT 쿼리와 트랜잭션은 한 번만 실행된다")
	void shouldCountOnceWhenRequestsArriveTogether() throws Exception {
		// given
		int requests = 50;
		CountDownLatch arrived = new CountDownLatch(requests);
		CountDownLatch secondQuery = new CountDownLatch(2);
		given(memberRepository.countByRoleAndStatus(MemberRole.ROLE_USER, MemberStatus.ACTIVE)).willAnswer(call -> {
			assertThat(arrived.await(5, TimeUnit.SECONDS)).as("50개 요청이 모두 준비됨").isTrue();
			// 요청이 겹쳐 조회하는 상태라면 이 사이에 두 번째 조회가 들어온다.
			secondQuery.countDown();
			secondQuery.await(300, TimeUnit.MILLISECONDS);
			return 50000L;
		});

		// when
		List<Long> results = new ArrayList<>();
		ExecutorService executor = Executors.newFixedThreadPool(requests);
		try {
			List<Future<Long>> futures = new ArrayList<>();
			for (int i = 0; i < requests; i++) {
				futures.add(executor.submit(() -> {
					arrived.countDown();
					return memberService.getActiveUserCount();
				}));
			}
			for (Future<Long> future : futures) {
				results.add(future.get(10, TimeUnit.SECONDS));
			}
		} finally {
			executor.shutdownNow();
		}

		// then
		assertThat(results).hasSize(requests).containsOnly(50000L);
		then(memberRepository).should(times(1)).countByRoleAndStatus(MemberRole.ROLE_USER, MemberStatus.ACTIVE);
		// 기다리는 요청이 트랜잭션을 시작하면 DB 커넥션을 쥔 채 기다리게 된다.
		then(transactionManager).should(times(1)).getTransaction(any());
	}

	@Test
	@DisplayName("COUNT 쿼리가 실패하면 원래 예외를 던지고, 실패는 저장하지 않아 다음 요청이 다시 조회한다")
	void shouldNotCacheFailure() {
		// given
		given(memberRepository.countByRoleAndStatus(MemberRole.ROLE_USER, MemberStatus.ACTIVE))
			.willThrow(new DataAccessResourceFailureException("DB 연결 실패"))
			.willReturn(50000L);

		// when & then
		assertThatThrownBy(() -> memberService.getActiveUserCount())
			.isInstanceOf(DataAccessResourceFailureException.class);
		assertThat(memberService.getActiveUserCount()).isEqualTo(50000L);
	}

	@Configuration
	@ImportAutoConfiguration(TransactionAutoConfiguration.class)
	@Import({CacheConfig.class, MemberServiceImpl.class})
	static class TestConfig {

		@Bean
		com.comatching.common.operations.FeatureGate features() {
			return mock(com.comatching.common.operations.FeatureGate.class);
		}

		@Bean
		LoginSessionStore sessions() {
			return mock(LoginSessionStore.class);
		}

		@Bean
		EntityManager entityManager() {
			return mock(EntityManager.class);
		}

		@Bean
		PlatformTransactionManager transactionManager() {
			return mock(PlatformTransactionManager.class);
		}

		@Bean
		MemberRepository memberRepository() {
			return mock(MemberRepository.class);
		}

		@Bean
		UserEventPublisher userEventPublisher() {
			return mock(UserEventPublisher.class);
		}

		@Bean
		ProfileImageProperties profileImageProperties() {
			return mock(ProfileImageProperties.class);
		}
	}
}
