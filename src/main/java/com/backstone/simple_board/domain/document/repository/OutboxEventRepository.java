package com.backstone.simple_board.domain.document.repository;

import com.backstone.simple_board.domain.document.entity.OutboxEvent;
import com.backstone.simple_board.domain.document.entity.OutboxStatus;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface OutboxEventRepository extends JpaRepository<OutboxEvent, Long> {
    // WAITING 상태의 이벤트 저장 순서대로 최대 100건 조회
    List<OutboxEvent> findTop100ByStatusOrderByIdDesc(OutboxStatus status);
}
