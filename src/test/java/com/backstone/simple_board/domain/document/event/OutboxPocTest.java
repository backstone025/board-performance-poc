package com.backstone.simple_board.domain.document.event;

import com.backstone.simple_board.domain.document.repository.DocumentRepository;
import com.backstone.simple_board.domain.document.repository.OutboxEventRepository;
import com.backstone.simple_board.domain.document.service.DocumentDualWriteExperimentService;
import com.backstone.simple_board.domain.document.service.NotificationStreamConsumer;
import com.backstone.simple_board.global.config.RedisStreamConfig;
import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.PendingMessage;
import org.springframework.data.redis.connection.stream.PendingMessages;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Slf4j
@SpringBootTest
@ActiveProfiles("test")
class OutboxPocTest {

    @Autowired
    private DocumentDualWriteExperimentService experimentService;

    @Autowired
    private DocumentRepository documentRepository;

    @Autowired
    private OutboxEventRepository outboxEventRepository;

    @Autowired
    private OutboxEventProcessor outboxEventProcessor;

    @Autowired
    private NotificationStreamConsumer streamConsumer;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @BeforeEach
    void setUp() {
        streamConsumer.resetTestState();
        outboxEventProcessor.resetTestState();

        // PEL 및 스트림 초기화
        PendingMessages pending = redisTemplate.opsForStream()
                .pending(RedisStreamConfig.STREAM_KEY, RedisStreamConfig.CONSUMER_GROUP, Range.unbounded(), 100);

        for(PendingMessage message : pending) {
            redisTemplate.opsForStream().acknowledge(
                    RedisStreamConfig.STREAM_KEY,
                    RedisStreamConfig.CONSUMER_GROUP,
                    message.getId()
            );
        }

        redisTemplate.opsForStream().trim(RedisStreamConfig.STREAM_KEY, 0);

        // DB 초기화
        documentRepository.deleteAll();
        outboxEventRepository.deleteAll();
    }

    @Test
    @DisplayName("[Test A] 트랜잭션 롤백 시 Document와 OutboxEvent 동시 롤백 검증")
    void verifyAtomicRollbackPreventsPhantomEvent() throws InterruptedException {
        // when: DB 저장과 OutboxEvent(WAITING) 저장 직후 예외 발생 -> 롤백
        assertThatThrownBy(() ->
                experimentService.createWithOutbox("롤백될 게시글", "글 내용입니다.", true)
        ).isInstanceOf(IllegalStateException.class);

        Thread.sleep(1500);     // 스케쥴러 폴링 주기보다 넉넉하게 주어, 릴레이가 주울 이벤트 있는지 확인

        // then: Document, OutboxEvent, Redis 적재 알림 발송 모두 0건이어야 한다.
        long documentCount = documentRepository.count();
        long outboxEventCount = outboxEventRepository.count();
        Long streamSize = redisTemplate.opsForStream().size(RedisStreamConfig.STREAM_KEY);
        int notifiedCount = streamConsumer.getProcessedCounter().get();

        log.info("[Test A 검증 완료] DB 게시글 수: {}, OutBox 수: {}, Redis 스트림 적재 수: {}, 알림 발송 수: {}",
                documentCount,
                outboxEventCount,
                streamSize,
                notifiedCount);

        assertThat(documentCount).isEqualTo(0L);
        assertThat(outboxEventCount).isEqualTo(0L);
        assertThat(streamSize).isEqualTo(0L);
        assertThat(notifiedCount).isEqualTo(0L);
    }

}