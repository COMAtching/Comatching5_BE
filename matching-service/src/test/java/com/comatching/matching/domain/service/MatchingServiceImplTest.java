package com.comatching.matching.domain.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.BDDMockito.*;

import java.time.LocalDate;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.dao.DataIntegrityViolationException;

import com.comatching.common.domain.enums.ContactFrequency;
import com.comatching.common.domain.enums.Gender;
import com.comatching.common.domain.enums.HobbyCategory;
import com.comatching.common.domain.enums.ItemType;
import com.comatching.common.dto.item.ItemConsumption;
import com.comatching.common.dto.member.ProfileResponse;
import com.comatching.common.dto.member.ProfileTagDto;
import com.comatching.common.exception.BusinessException;
import com.comatching.common.exception.code.ErrorCode;
import com.comatching.common.exception.code.GeneralErrorCode;
import com.comatching.common.operations.Feature;
import com.comatching.matching.domain.component.MatchingItemPolicy;
import com.comatching.matching.domain.component.MatchingProcessor;
import com.comatching.matching.domain.dto.MatchingRequest;
import com.comatching.matching.domain.dto.MatchingResponse;
import com.comatching.matching.domain.entity.MatchingCandidate;
import com.comatching.matching.domain.ticket.MatchingTicketService;
import com.comatching.matching.global.exception.MatchingErrorCode;
import com.comatching.matching.infra.client.MemberClient;

@ExtendWith(MockitoExtension.class)
class MatchingServiceImplTest {
	private static final String TICKET = "ticket-request";

	@Mock com.comatching.common.operations.FeatureGate features;

	@InjectMocks
	private MatchingServiceImpl matchingService;

	@Mock
	private MemberClient memberClient;

	@Mock
	private MatchingTicketService tickets;

	@Mock
	private MatchingResultRecorder resultRecorder;

	@Mock
	private RedissonClient redis;

	@Mock
	private RLock lock;

	@Mock
	private MatchingItemPolicy matchingItemPolicy;

	@Mock
	private MatchingProcessor matchingProcessor;

	@BeforeEach
	void acquireLock() throws InterruptedException {
		lenient().when(redis.getLock("MATCHING_REQUEST:1")).thenReturn(lock);
		lenient().when(lock.tryLock(anyLong(), any())).thenReturn(true);
		lenient().when(tickets.start(1L)).thenReturn(TICKET);
	}

	@org.junit.jupiter.params.ParameterizedTest
	@org.junit.jupiter.params.provider.ValueSource(strings = {"ENF", "EE", "EI", "NS", "PJ", "A", " E"})
	void invalidPreferenceIsRejectedBeforeAnyProfileOrTicketAccess(String traits) {
		var request = new MatchingRequest(null, traits, null, null, false, null);
		assertThatThrownBy(() -> matchingService.match(1L, request)).isInstanceOfSatisfying(BusinessException.class,
			e -> assertThat(e.getErrorCode()).isEqualTo(MatchingErrorCode.INVALID_MBTI_PREFERENCE));
		verifyNoInteractions(memberClient, tickets, matchingProcessor, resultRecorder);
	}

	@org.junit.jupiter.params.ParameterizedTest
	@org.junit.jupiter.params.provider.NullAndEmptySource
	@org.junit.jupiter.params.provider.ValueSource(strings = {"E", "EN", "NJ"})
	void validPartialPreferencesArePreserved(String traits) {
		new MatchingRequest(null, traits, null, null, false, null).validateMbtiPreference();
	}

	@Test
	void stoppedMatchingDoesNotConsumeTickets() {
		willThrow(new BusinessException(com.comatching.common.exception.code.GeneralErrorCode.FEATURE_CLOSED))
			.given(features).requireOpen(com.comatching.common.operations.Feature.MATCHING);
		assertThatThrownBy(() -> matchingService.match(1L, new MatchingRequest(null, null, null, null, false, null)))
			.isInstanceOf(BusinessException.class);
		verifyNoInteractions(memberClient, tickets, matchingProcessor, resultRecorder);
	}

	private ProfileResponse createProfile(Long memberId, Gender gender) {
		return ProfileResponse.builder()
			.memberId(memberId)
			.gender(gender)
			.mbti("ISTJ")
			.major("컴퓨터공학과")
			.birthDate(LocalDate.of(2000, 1, 1))
			.isMatchable(true)
			.build();
	}

	private ProfileResponse createProfileWithTags(Long memberId, Gender gender) {
		return ProfileResponse.builder()
			.memberId(memberId)
			.gender(gender)
			.mbti("ISTJ")
			.major("컴퓨터공학과")
			.birthDate(LocalDate.of(2000, 1, 1))
			.isMatchable(true)
			.tags(List.of(
				new ProfileTagDto("계란형 얼굴"),
				new ProfileTagDto("밝은 분위기")
			))
			.build();
	}

	private MatchingCandidate createCandidate(Long memberId) {
		return MatchingCandidate.create(
			memberId, 1L, Gender.FEMALE, "ENFP", "디자인학과",
			ContactFrequency.FREQUENT, List.of(HobbyCategory.SPORTS),
			LocalDate.of(2000, 1, 1), true
		);
	}

	@Nested
	@DisplayName("match 메서드")
	class Match {
		private final MatchingRequest request = new MatchingRequest(null, "IS", null, null, true, null);
		private final ProfileResponse myProfile = createProfile(1L, Gender.MALE);
		private final List<ItemConsumption> consumptions = List.of(
			new ItemConsumption(ItemType.MATCHING_TICKET, 1),
			new ItemConsumption(ItemType.OPTION_TICKET, 1)
		);

		@BeforeEach
		void setUp() {
			lenient().when(memberClient.getProfile(1L)).thenReturn(myProfile);
			lenient().when(memberClient.getProfile(2L)).thenReturn(createProfileWithTags(2L, Gender.FEMALE));
			lenient().when(memberClient.getProfile(3L)).thenReturn(createProfile(3L, Gender.FEMALE));
			lenient().when(matchingItemPolicy.determine(request)).thenReturn(consumptions);
		}

		@Test
		@DisplayName("차감 기록, 차감, 매칭, 결과 저장 순서로 처리하고 환불하지 않는다")
		void shouldReturnMatchingResponseOnSuccess() {
			given(matchingProcessor.process(1L, myProfile, request)).willReturn(createCandidate(2L));

			MatchingResponse response = matchingService.match(1L, request);

			assertThat(response.memberId()).isEqualTo(2L);
			assertThat(response.tags()).extracting(ProfileTagDto::tag)
				.containsExactly("계란형 얼굴", "밝은 분위기");
			var order = inOrder(tickets, matchingProcessor, resultRecorder, lock);
			order.verify(tickets).start(1L);
			order.verify(tickets).deduct(1L, TICKET, consumptions);
			order.verify(matchingProcessor).process(1L, myProfile, request);
			order.verify(resultRecorder).record(TICKET, 1L, 2L, request);
			order.verify(lock).unlock();
			verify(tickets, never()).refund(any(), any());
		}

		@Test
		@DisplayName("차감에 실패하면 차감 여부와 관계없이 환불하고 매칭하지 않는다")
		void shouldRefundWhenDeductFails() {
			willThrow(new BusinessException(MatchingErrorCode.NOT_ENOUGH_ITEM))
				.given(tickets).deduct(1L, TICKET, consumptions);

			assertMatchFailsWith(MatchingErrorCode.NOT_ENOUGH_ITEM);

			verify(tickets).refund(1L, TICKET);
			verifyNoInteractions(matchingProcessor, resultRecorder);
		}

		@Test
		@DisplayName("맞는 후보가 없으면 환불한다")
		void shouldRefundWhenNoCandidate() {
			given(matchingProcessor.process(1L, myProfile, request))
				.willThrow(new BusinessException(MatchingErrorCode.NO_MATCHING_CANDIDATE));

			assertMatchFailsWith(MatchingErrorCode.NO_MATCHING_CANDIDATE);

			verify(tickets).refund(1L, TICKET);
			verify(lock).unlock();
		}

		@Test
		@DisplayName("상대 프로필 조회에 실패하면 환불하고 결과를 저장하지 않는다")
		void shouldRefundWhenPartnerProfileLookupFails() {
			given(matchingProcessor.process(1L, myProfile, request)).willReturn(createCandidate(2L));
			given(memberClient.getProfile(2L)).willThrow(new IllegalStateException("user-service down"));

			assertThatThrownBy(() -> matchingService.match(1L, request)).hasMessage("user-service down");

			verify(tickets).refund(1L, TICKET);
			verifyNoInteractions(resultRecorder);
		}

		@Test
		@DisplayName("탈퇴 회원의 매칭 가능한 후보가 남아도 결과를 저장하지 않고 환불한다")
		void shouldRejectWithdrawnPartnerWithStaleCandidate() {
			// 탈퇴 시 실제 프로필은 비활성화되지만 후보 삭제 이벤트는 아직 반영되지 않은 상태.
			given(matchingProcessor.process(1L, myProfile, request)).willReturn(createCandidate(2L));
			given(memberClient.getProfile(2L))
				.willReturn(ProfileResponse.builder().memberId(2L).isMatchable(false).build());

			assertMatchFailsWith(MatchingErrorCode.NO_MATCHING_CANDIDATE);

			verify(tickets).refund(1L, TICKET);
			verifyNoInteractions(resultRecorder);
		}

		@Test
		@DisplayName("결과 저장에 실패하면 환불한다")
		void shouldRefundWhenRecordFails() {
			given(matchingProcessor.process(1L, myProfile, request)).willReturn(createCandidate(2L));
			willThrow(new IllegalStateException("commit failed"))
				.given(resultRecorder).record(TICKET, 1L, 2L, request);

			assertThatThrownBy(() -> matchingService.match(1L, request)).hasMessage("commit failed");

			verify(tickets).refund(1L, TICKET);
		}

		@Test
		@DisplayName("상대가 겹치면 추가로 차감하지 않고 한 번 더 매칭한다")
		void shouldRetryOnceWithoutAdditionalDeductionWhenPairKeyConflicts() {
			given(matchingProcessor.process(1L, myProfile, request))
				.willReturn(createCandidate(2L), createCandidate(3L));
			willThrow(pairKeyConflict()).given(resultRecorder).record(TICKET, 1L, 2L, request);

			assertThat(matchingService.match(1L, request).memberId()).isEqualTo(3L);

			verify(tickets).deduct(1L, TICKET, consumptions);
			verify(resultRecorder).record(TICKET, 1L, 3L, request);
			verify(tickets, never()).refund(any(), any());
		}

		@Test
		@DisplayName("다시 매칭한 상대도 겹치면 환불한다")
		void shouldRefundWhenPairKeyConflictRetryAlsoFails() {
			given(matchingProcessor.process(1L, myProfile, request))
				.willReturn(createCandidate(2L), createCandidate(3L));
			willThrow(pairKeyConflict()).given(resultRecorder).record(any(), any(), any(), any());

			assertMatchFailsWith(MatchingErrorCode.NO_MATCHING_CANDIDATE);

			verify(resultRecorder, times(2)).record(any(), any(), any(), any());
			verify(tickets, times(1)).refund(1L, TICKET);
		}

		@Test
		@DisplayName("잘못된 나이 제한이면 차감을 시작하지 않는다")
		void shouldThrowBeforeDeductWhenAgeLimitIsInvalid() {
			var invalid = new MatchingRequest(null, null, null, null, false, null, 29, 20);

			assertThatThrownBy(() -> matchingService.match(1L, invalid)).isInstanceOf(BusinessException.class);

			verifyNoInteractions(tickets);
			verify(lock).unlock();
		}

		@Test
		@DisplayName("같은 회원의 매칭이 처리 중이면 차감하지 않고 거절한다")
		void shouldRejectWhenLockIsBusy() throws InterruptedException {
			given(lock.tryLock(anyLong(), any())).willReturn(false);

			assertMatchFailsWith(GeneralErrorCode.TOO_MANY_REQUEST);

			verifyNoInteractions(memberClient, tickets);
			verify(lock, never()).unlock();
		}

		@Test
		@DisplayName("락을 기다리는 사이 매칭이 종료되면 차감하지 않는다")
		void shouldCheckFeatureAfterAcquiringLock() throws InterruptedException {
			willThrow(new BusinessException(GeneralErrorCode.FEATURE_CLOSED))
				.given(features).requireOpen(Feature.MATCHING);

			assertMatchFailsWith(GeneralErrorCode.FEATURE_CLOSED);

			var order = inOrder(lock, features);
			order.verify(lock).tryLock(anyLong(), any());
			order.verify(features).requireOpen(Feature.MATCHING);
			order.verify(lock).unlock();
			verifyNoInteractions(tickets);
		}

		@Test
		@DisplayName("락 해제가 실패해도 저장된 매칭 결과를 돌려준다")
		void shouldReturnResultEvenIfUnlockFails() {
			given(matchingProcessor.process(1L, myProfile, request)).willReturn(createCandidate(2L));
			willThrow(new IllegalMonitorStateException("expired")).given(lock).unlock();

			assertThat(matchingService.match(1L, request).memberId()).isEqualTo(2L);
		}

		private void assertMatchFailsWith(ErrorCode errorCode) {
			assertThatThrownBy(() -> matchingService.match(1L, request))
				.isInstanceOfSatisfying(BusinessException.class,
					e -> assertThat(e.getErrorCode()).isEqualTo(errorCode));
		}
	}

	private DataIntegrityViolationException pairKeyConflict() {
		return new DataIntegrityViolationException("Duplicate entry for key 'uk_history_pair_key'");
	}
}
