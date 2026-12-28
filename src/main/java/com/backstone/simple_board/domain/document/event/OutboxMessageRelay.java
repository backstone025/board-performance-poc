package com.backstone.simple_board.domain.document.event;

import com.backstone.simple_board.domain.document.entity.OutboxEvent;
import com.backstone.simple_board.domain.document.entity.OutboxStatus;
import com.backstone.simple_board.domain.document.repository.OutboxEventRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "outbox.relay.enabled", havingValue = "true", matchIfMissing = false)
public class OutboxMessageRelay {
    private final OutboxEventRepository outboxEventRepository;
    private final OutboxEventProcessor outboxEventProcessor;

    /**
     * 2026.12.23
     * <br/>
     * 트랜잭션 자가호출 문제
     * <br/>
     * OutboxEventProcess 클래스에서 한곳에 묶어 구현하면 outboxEventProcessor 호출할 경우 같은 클래스 내에서 호출하게 되고,
     * 결과적으로 @Transactional에 대한 프록시 객체를 무시하고 넘어가기에 따로 클래스를 두어 해결함
     */
    @Scheduled(fixedRate = 1000)
    public void relayPendingEvents() {
        List<OutboxEvent> waitingEvents = outboxEventRepository.findTop100ByStatusOrderByIdAsc(OutboxStatus.WAITING);

        for(OutboxEvent outboxEvent : waitingEvents) {
            outboxEventProcessor.processSingleEvent(outboxEvent);
        }
    }
}
