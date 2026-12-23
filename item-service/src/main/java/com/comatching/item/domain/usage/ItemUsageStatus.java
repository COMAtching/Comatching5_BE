package com.comatching.item.domain.usage;

public enum ItemUsageStatus {
	USED,
	REFUNDED,
	// 차감보다 취소가 먼저 도착한 요청. 늦게 온 차감을 거부하기 위해 남긴다.
	CANCELED
}
