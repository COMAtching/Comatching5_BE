package com.comatching.item.domain.usage;

import java.time.LocalDateTime;
import java.util.List;

import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import com.comatching.common.dto.item.ItemConsumption;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * 호출한 서비스가 정한 요청 번호별 차감 기록.
 * 같은 요청이 여러 번 와도 차감과 환불을 한 번씩만 처리하고, 환불할 품목과 수량을 이 기록에서 읽는다.
 */
@Entity
@Getter
@Table(name = "item_usage", indexes = @Index(name = "idx_item_usage_member", columnList = "member_id, created_at"))
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class ItemUsage {

	@Id
	@Column(name = "request_id", length = 36)
	private String requestId;

	@Column(name = "member_id", nullable = false)
	private Long memberId;

	@Enumerated(EnumType.STRING)
	@JdbcTypeCode(SqlTypes.VARCHAR)
	@Column(nullable = false, length = 20)
	private ItemUsageStatus status;

	@JdbcTypeCode(SqlTypes.JSON)
	@Column(nullable = false)
	private List<ItemConsumption> items;

	@Column(name = "created_at", nullable = false, updatable = false)
	private LocalDateTime createdAt;

	@Column(name = "refunded_at")
	private LocalDateTime refundedAt;

	private ItemUsage(String requestId, Long memberId, ItemUsageStatus status, List<ItemConsumption> items) {
		this.requestId = requestId;
		this.memberId = memberId;
		this.status = status;
		this.items = items;
		this.createdAt = LocalDateTime.now();
	}

	public static ItemUsage used(String requestId, Long memberId, List<ItemConsumption> items) {
		return new ItemUsage(requestId, memberId, ItemUsageStatus.USED, items);
	}

	public static ItemUsage canceled(String requestId, Long memberId) {
		return new ItemUsage(requestId, memberId, ItemUsageStatus.CANCELED, List.of());
	}

	public void refund() {
		this.status = ItemUsageStatus.REFUNDED;
		this.refundedAt = LocalDateTime.now();
	}
}
