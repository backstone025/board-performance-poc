package com.backstone.simple_board.domain.document.event;

import com.backstone.simple_board.domain.document.entity.OutboxEvent;
import com.backstone.simple_board.domain.document.repository.OutboxEventRepository;
import com.backstone.simple_board.domain.document.service.DocumentStreamProducer;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.util.concurrent.atomic.AtomicBoolean;

@Slf4j
@Component
@RequiredArgsConstructor
public class OutboxEventProcessor {
    private final OutboxEventRepository outboxEventRepository;
    private final DocumentStreamProducer streamProducer;
    private final ObjectMapper objectMapper;

    // [Test B] 브로커 장애 시뮬레이션 플래그
    @Getter
    private final AtomicBoolean simulateBrokerFailure = new AtomicBoolean(false);

    // [Test C] XADD 성공 직후 DB 상태 갱신 실패 시뮬레이션 플래그
    @Getter
    private final AtomicBoolean simulateMarkDoneFailure = new AtomicBoolean(false);

    @Transactional
    public void processSingleEvent(OutboxEvent outboxEvent) {
        try {
            // 1. JSON payload 역직렬화
            DocumentCreatedEvent event = objectMapper.readValue(outboxEvent.getPayload(), DocumentCreatedEvent.class);

            // 2. [Test B] 브로커 장애 시뮬레이션
            if (simulateBrokerFailure.get()) {
                throw new IllegalStateException("RedisConnectionFailureException: Outbox 릴레이 발행 시점 브로커 타임아웃");
            }

            // 3. Redis Streams 발행(XADD)
            streamProducer.publish(event);

            // 4. [Test C] 발생 성공하였으나, DB 상태 갱신 직전 장애 시뮬레이션
            if (simulateMarkDoneFailure.get()) {
                throw new IllegalStateException("DB 장애 시뮬레이션: XADD 성공 후 markDone() 실패");
            }

            // 5. 발행 완료 처리
            outboxEvent.markDone();
            outboxEventRepository.save(outboxEvent);
            log.info("[Outbox Relay] 발행 및 DONE 갱신 완료 - OutboxId: {}, MessageId: {}",
                    outboxEvent.getId(),
                    outboxEvent.getMessageId()
            );

        } catch (Exception e) {
            outboxEvent.markFailed();
            outboxEventRepository.save(outboxEvent);
            log.error("[Outbox Relay] 발생 실패 - OutboxId: {}, MessageId: {}, FailCount: {}, Status: {}, reason: {}",
                    outboxEvent.getId(),
                    outboxEvent.getMessageId(),
                    outboxEvent.getFailCount(),
                    outboxEvent.getStatus(),
                    e.getMessage());
        }
    }

    public void resetTestState() {
        simulateBrokerFailure.set(false);
        simulateMarkDoneFailure.set(false);
    }

}
