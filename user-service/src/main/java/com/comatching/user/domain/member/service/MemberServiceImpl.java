package com.comatching.user.domain.member.service;

import java.util.Optional;

import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityNotFoundException;
import jakarta.persistence.LockModeType;
import org.springframework.transaction.annotation.Propagation;

import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import com.comatching.common.domain.enums.MemberRole;
import com.comatching.common.domain.enums.MemberStatus;
import com.comatching.common.dto.auth.MemberLoginDto;
import com.comatching.common.dto.member.OrdererInfoDto;
import com.comatching.common.dto.auth.SocialLoginRequestDto;
import com.comatching.common.exception.BusinessException;
import com.comatching.common.operations.Feature;
import com.comatching.common.operations.FeatureGate;
import com.comatching.user.domain.event.UserEventPublisher;
import com.comatching.user.domain.auth.service.LoginSessionStore;
import com.comatching.user.domain.member.entity.Member;
import com.comatching.user.domain.member.repository.MemberRepository;
import com.comatching.user.global.config.CacheConfig;
import com.comatching.user.global.config.ProfileImageProperties;
import com.comatching.user.global.exception.UserErrorCode;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class MemberServiceImpl implements MemberService {

	private static final String DEFAULT_PROFILE_IMAGE_FILENAME = "default.png";

	private final MemberRepository memberRepository;
	private final FeatureGate features;
	private final LoginSessionStore sessions;
	private final EntityManager entityManager;
	private final UserEventPublisher eventPublisher;
	private final ProfileImageProperties profileImageProperties;

	@Override
	@Transactional
	public MemberLoginDto socialLogin(SocialLoginRequestDto request) {

		Member member = memberRepository.findBySocialTypeAndSocialId(request.provider(), request.providerId())
			.orElseGet(() -> registerSocialMember(request));

		return toLoginDto(member);
	}

	@Override
	@Transactional
	public void createMember(String email, String encodedPassword) {

		if (memberRepository.existsByEmail(email)) {
			throw new BusinessException(UserErrorCode.DUPLICATE_EMAIL);
		}

		registerMember(email, encodedPassword);
	}

	@Override
	public Member getMemberById(Long memberId) {

		return memberRepository.findById(memberId)
			.orElseThrow(() -> new BusinessException(UserErrorCode.USER_NOT_EXIST));
	}

	@Override
	@Transactional(propagation = Propagation.MANDATORY)
	public Member getMemberByIdForUpdate(Long memberId) {
		try {
			Member member = entityManager.getReference(Member.class, memberId);
			// A login request may already have the pre-verification member in its persistence context.
			entityManager.refresh(member, LockModeType.PESSIMISTIC_WRITE);
			return member;
		} catch (EntityNotFoundException e) {
			throw new BusinessException(UserErrorCode.USER_NOT_EXIST);
		}
	}

	@Override
	public Optional<String> findNotificationEmail(Long memberId) {
		return memberRepository.findById(memberId)
				.filter(member -> member.getStatus() != MemberStatus.WITHDRAWN)
				.map(Member::getEmail)
				.filter(StringUtils::hasText);
	}

	@Override
	public Member getMemberByEmail(String email) {
		return memberRepository.findByEmail(email)
			.orElseThrow(() -> new BusinessException(UserErrorCode.USER_NOT_EXIST));
	}

	@Override
	@Transactional
	public void updatePassword(String email, String encryptedPassword) {
		Member member = memberRepository.findByEmailForUpdate(email)
			.orElseThrow(() -> new BusinessException(UserErrorCode.USER_NOT_EXIST));

		sessions.endAll(member.getId());
		member.changePassword(encryptedPassword);
	}

	@Override
	@Transactional
	public void withdrawMember(Long memberId) {
		Member member = getMemberByIdForUpdate(memberId);
		sessions.endAll(memberId);

		String email = member.getEmail();
		member.withdraw(resolveWithdrawnProfileImageUrl());

		// Kafka 이벤트 발행
		eventPublisher.sendWithdrawEvent(memberId, email);
	}

	@Override
	@Cacheable(cacheNames = CacheConfig.PARTICIPANT_COUNT, sync = true)
	public long getActiveUserCount() {
		return memberRepository.countByRoleAndStatus(MemberRole.ROLE_USER, MemberStatus.ACTIVE);
	}

	@Override
	@Transactional
	public void updateRealName(Long memberId, String realName) {
		if (!StringUtils.hasText(realName)) {
			throw new BusinessException(UserErrorCode.INVALID_REAL_NAME);
		}

		Member member = memberRepository.findById(memberId)
			.orElseThrow(() -> new BusinessException(UserErrorCode.USER_NOT_EXIST));

		member.updateRealName(realName.trim());
	}

	@Override
	public String getRealName(Long memberId) {
		Member member = memberRepository.findById(memberId)
			.orElseThrow(() -> new BusinessException(UserErrorCode.USER_NOT_EXIST));

		return member.getRealName();
	}

	@Override
	public OrdererInfoDto getOrdererInfo(Long memberId) {
		Member member = memberRepository.findById(memberId)
			.orElseThrow(() -> new BusinessException(UserErrorCode.USER_NOT_EXIST));

		String nickname = member.getProfile() != null ? member.getProfile().getNickname() : null;
		return new OrdererInfoDto(member.getId(), member.getRealName(), nickname);
	}

	private String resolveWithdrawnProfileImageUrl() {
		return DefaultProfileImageUrlBuilder.build(profileImageProperties, DEFAULT_PROFILE_IMAGE_FILENAME);
	}

	private Member registerSocialMember(SocialLoginRequestDto request) {
		features.requireOpen(Feature.LOGIN);
		Member newMember = Member.builder()
			.email(request.email())
			.password(null)
			.socialType(request.provider())
			.socialId(request.providerId())
			.role(MemberRole.ROLE_GUEST)
			.status(MemberStatus.ACTIVE)
			.build();

		return memberRepository.save(newMember);
	}

	private void registerMember(String email, String encodedPassword) {
		Member member = Member.builder()
			.email(email)
			.password(encodedPassword)
			.role(MemberRole.ROLE_GUEST)
			.status(MemberStatus.ACTIVE)
			.socialType(null)
			.socialId(null)
			.build();

		memberRepository.save(member);
	}

	private MemberLoginDto toLoginDto(Member member) {
		return MemberLoginDto.builder()
			.id(member.getId())
			.authVersion(member.getAuthVersion())
			.email(member.getEmail())
			.password(member.getPassword())
			.role(member.getRole().name())
			.status(member.getStatus().name())
			.socialType(member.getSocialType())
			.socialId(member.getSocialId())
			.nickname(member.getProfile() != null ? member.getProfile().getNickname() : null)
			.build();
	}
}
