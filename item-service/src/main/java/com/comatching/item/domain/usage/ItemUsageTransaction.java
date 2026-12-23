package com.comatching.item.domain.usage;

import java.util.List;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.comatching.common.domain.enums.ItemRoute;
import com.comatching.common.dto.item.AddItemRequest;
import com.comatching.common.dto.item.ItemConsumption;
import com.comatching.common.exception.BusinessException;
import com.comatching.common.exception.code.GeneralErrorCode;
import com.comatching.item.domain.item.service.ItemService;
import com.comatching.item.global.exception.ItemErrorCode;

import lombok.RequiredArgsConstructor;

/** 기록과 재고 변경을 함께 커밋한다. {@link ItemUsageService}가 재고 락을 잡은 뒤에만 호출한다. */
@Service
@Transactional
@RequiredArgsConstructor
class ItemUsageTransaction {

	// 환불 품목은 만료되지 않으므로 이 값은 쓰이지 않는다.
	private static final int REFUND_EXPIRE_DAYS = 30;

	private final ItemUsageRepository usages;
	private final ItemService items;

	public void use(Long memberId, String requestId, List<ItemConsumption> consumptions) {
		ItemUsage usage = find(memberId, requestId);
		if (usage != null) {
			if (usage.getStatus() == ItemUsageStatus.USED) {
				return;
			}
			throw new BusinessException(ItemErrorCode.USAGE_ALREADY_CANCELED);
		}

		// 요청 번호가 기본 키라서 락 없이 겹쳐 들어와도 한쪽만 커밋된다.
		usages.saveAndFlush(ItemUsage.used(requestId, memberId, consumptions));
		for (ItemConsumption consumption : consumptions) {
			items.useUnderInventoryLock(memberId, consumption.itemType(), consumption.quantity());
		}
	}

	public void refund(Long memberId, String requestId) {
		ItemUsage usage = find(memberId, requestId);
		if (usage == null) {
			usages.saveAndFlush(ItemUsage.canceled(requestId, memberId));
			return;
		}
		if (usage.getStatus() != ItemUsageStatus.USED) {
			return;
		}

		for (ItemConsumption consumption : usage.getItems()) {
			items.addUnderInventoryLock(memberId, new AddItemRequest(
				consumption.itemType(), consumption.quantity(), ItemRoute.REFUND, REFUND_EXPIRE_DAYS));
		}
		usage.refund();
	}

	private ItemUsage find(Long memberId, String requestId) {
		// 없는 번호를 잠금 조회하면 MySQL 이 빈 구간을 잠가 다른 회원의 INSERT 와 교착된다. 있을 때만 잠근다.
		if (!usages.existsById(requestId)) {
			return null;
		}
		ItemUsage usage = usages.findForUpdate(requestId).orElseThrow();
		if (!usage.getMemberId().equals(memberId)) {
			throw new BusinessException(GeneralErrorCode.INVALID_INPUT_VALUE, "다른 회원의 차감 요청 번호입니다.");
		}
		return usage;
	}
}
