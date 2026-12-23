package com.comatching.item.domain.usage;

import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

import jakarta.persistence.LockModeType;

public interface ItemUsageRepository extends JpaRepository<ItemUsage, String> {

	/** Redis 락이 유실돼도 같은 요청의 차감·환불이 겹치지 않도록 행을 잠근다. 이미 있는 번호에만 쓴다. */
	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("SELECT u FROM ItemUsage u WHERE u.requestId = :requestId")
	Optional<ItemUsage> findForUpdate(String requestId);
}
