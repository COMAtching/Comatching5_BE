package com.comatching.matching.infra.client;

import java.util.List;

import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;

import com.comatching.common.dto.item.ItemConsumption;

@FeignClient(name = "item-service", url = "${item-service.url}")
public interface ItemClient {

	/** 전부 차감하거나 하나도 차감하지 않는다. 같은 requestId 로 다시 보내도 한 번만 차감한다. */
	@PostMapping("/api/internal/items/usages/{requestId}")
	void useItems(
		@RequestHeader("X-Member-Id") Long memberId,
		@PathVariable("requestId") String requestId,
		@RequestBody List<ItemConsumption> items
	);

	/** 차감한 만큼 한 번만 되돌린다. 차감 기록이 없으면 그 번호의 차감을 막아 둔다. */
	@PostMapping("/api/internal/items/usages/{requestId}/refund")
	void refundUsage(
		@RequestHeader("X-Member-Id") Long memberId,
		@PathVariable("requestId") String requestId
	);
}
