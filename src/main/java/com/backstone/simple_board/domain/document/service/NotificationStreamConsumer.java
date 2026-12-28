package com.backstone.simple_board.domain.document.service;

import com.backstone.simple_board.global.config.RedisStreamConfig;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.stream.StreamListener;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

@Slf4j
@Component
@RequiredArgsConstructor
public class NotificationStreamConsumer implements StreamListener<String, MapRecord<String, String, String>> {
    private static final String IDEMPOTENCY_KEY_PREFIX = "idempotency:event:";  // 멱등성 키 접두사

    @Getter
    private final AtomicBoolean simulateFailure = new AtomicBoolean(false);

    @Getter
    private final AtomicInteger processedCounter = new AtomicInteger(0);

    private final StringRedisTemplate redisTemplate;

    private final ObjectMapper objectMapper;

    @Override
    public void onMessage(MapRecord<String, String, String> message) {
        String eventId;
        long documentId;
        String title;
        long latencyMs;

        /*
          eventId 유무로 Polling, CDC 분기 나누기

          - Polling -> eventId가 존재
          { "eventId": "...", "documentId": "...", "title": "...", "occurredAt": "..." }

          - CDC -> eventId 존재하지 않음
          { "{\"id\":14}": "{\"before\":null,\"after\":{\"message_id\":\"...\",\"payload\":\"...\"},\"op\":\"c\",...}" }
         */
        Map<String, String> value = message.getValue();
        if (value.containsKey("eventId")) {
            // Polling (OutboxMessageRelay) 포맷
            eventId = value.get("eventId");
            documentId = Long.parseLong(value.get("documentId"));
            title = value.get("title");
            long occurredAtMs = Instant.parse(value.get("occurredAt")).toEpochMilli();
            latencyMs = System.currentTimeMillis() - occurredAtMs;
        } else {
            // CDC(Debezium) 포맷
            try {
                // Debezium은 Map의 첫 번째 entry value에 이벤트 JSON 문자열을 넣어서 보낸다.
                String rawJson = message.getValue().values().iterator().next();
                JsonNode root = objectMapper.readTree(rawJson);

                // op가 c(생성) 혹은 r(snapshot)일 때만 처리한다.(u, d는 무시 -> XACK)
                String op = root.path("op").asText();
                if (!"c".equals(op) && !"r".equals(op)) {
                    log.debug("[Stream Consumer 스킵] 지원하지 않는 op: {}, RecordId: {}", op, message.getId());
                    acknowledge(message);
                    return;
                }

                JsonNode after = root.path("after");
                eventId = after.path("message_id").asText();

                // occurred_at(μs) -> ms로 변환하여 Source-to-target Latency 계산
                long occurredAtMs = after.path("occurred_at").asLong() / 1000;
                latencyMs = System.currentTimeMillis() - occurredAtMs;

                // payload 컬럼 자체가 JSON 문자열 -> 파싱
                JsonNode payloadNode = objectMapper.readTree(after.path("payload").asText());
                documentId = payloadNode.path("documentId").asLong();
                title = payloadNode.path("title").asText();
            } catch (Exception e) {
                log.error("[Stream Consumer 파싱 실패] RecordId: {}, Raw: {}", message.getId(), message.getValue(), e);
                acknowledge(message);
                return;
            }
        }
        log.info("[Stream Consumer] 메시지 수신 Message: {}, RecordId: {}, EventId: {}, DocumentId: {}, Latency: {}ms",
                Thread.currentThread().getName(), message.getId(), eventId, documentId, latencyMs);


        // 컨슈머 장애 시뮬레이션: 예외 발생 시 XACK 호출하지 않아 PEL에 잔류
        if (simulateFailure.get()) {
            log.error("[Stream Consumer 장애 발생] XACK 미처리 상태로 작업 중단. RecordId: {}, EventId: {}",
                    message.getId(), eventId);
            throw new IllegalStateException("컨슈머 알림 처리 중 일시 장애 발생");
        }

        // 멱등성 검증: SETNX(sendIfAbsent)로 이미 처리된 eventId인지 확인
        String idempotencyKey = IDEMPOTENCY_KEY_PREFIX + eventId;
        Boolean isFirstProcess = redisTemplate.opsForValue()
                .setIfAbsent(idempotencyKey, "PROCESSED", Duration.ofHours(24));
        if (Boolean.FALSE.equals(isFirstProcess)) {
            log.warn("[Stream Consumer 중복 감지] 이미 처리된 이벤트이므로 실제 발송 생략 후 XACK. EventId: {}", eventId);
            acknowledge(message);
            return;
        }

        // 실제 알림 발송
        processedCounter.incrementAndGet();
        log.info("[Stream Consumer 알림 발송 완료] DocumentId: {}, Title: {}, 누적 처리 건수: {}",
                documentId, title, processedCounter.get());

        acknowledge(message);
    }

    // 수동 XACK 반환(PEL 제거)
    private void acknowledge(MapRecord<String, String, String> message) {
        redisTemplate.opsForStream().acknowledge(
                RedisStreamConfig.STREAM_KEY,
                RedisStreamConfig.CONSUMER_GROUP,
                message.getId()
        );
        log.info("[Stream Consumer XACK 완료] RecordId: {}", message.getId());
    }

    public void resetTestState() {
        simulateFailure.set(false);
        processedCounter.set(0);
    }
}
