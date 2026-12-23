package com.comatching.item.domain.usage;

import java.util.Collection;
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.stereotype.Service;

import com.comatching.common.domain.enums.ItemType;
import com.comatching.common.dto.item.ItemConsumption;
import com.comatching.common.exception.BusinessException;
import com.comatching.common.exception.code.GeneralErrorCode;

import lombok.RequiredArgsConstructor;

/**
 * 여러 품목을 한 번에 차감하고, 요청 번호로 되돌린다.
 * 차감은 요청한 품목의 재고 락만 잡는다. 환불할 품목은 기록을 읽어야 알 수 있으므로 전부 잡는다.
 */
@Service
@RequiredArgsConstructor
public class ItemUsageService {

	// 호출 쪽 읽기 제한(3초)보다 짧아야 락 경합이 응답 없음이 아니라 거절로 전달된다.
	private static final long LOCK_WAIT_SECONDS = 2;

	private final ItemUsageTransaction transaction;
	private final RedissonClient redis;

	public void use(Long memberId, String requestId, List<ItemConsumption> consumptions) {
		if (consumptions.isEmpty()) {
			throw new BusinessException(GeneralErrorCode.INVALID_INPUT_VALUE, "차감할 아이템이 없습니다.");
		}
		withInventoryLock(memberId, consumptions.stream().map(ItemConsumption::itemType).toList(),
			() -> transaction.use(memberId, requestId, consumptions));
	}

	public void refund(Long memberId, String requestId) {
		withInventoryLock(memberId, EnumSet.allOf(ItemType.class), () -> transaction.refund(memberId, requestId));
	}

	private void withInventoryLock(Long memberId, Collection<ItemType> types, Runnable action) {
		RLock inventory = redis.getMultiLock(types.stream().distinct()
			.map(type -> "item:inventory:" + memberId + ":" + type)
			.sorted().map(redis::getLock).toArray(RLock[]::new));
		try {
			if (!inventory.tryLock(LOCK_WAIT_SECONDS, TimeUnit.SECONDS)) {
				throw new BusinessException(GeneralErrorCode.TOO_MANY_REQUEST);
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new BusinessException(GeneralErrorCode.INTERNAL_SERVICE_UNAVAILABLE);
		}
		try {
			action.run(); // 별도 빈의 트랜잭션이라 반환 시점에 커밋까지 끝난다.
		} finally {
			inventory.unlock();
		}
	}
}
