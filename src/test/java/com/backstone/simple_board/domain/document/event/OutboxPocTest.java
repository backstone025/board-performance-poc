package com.backstone.simple_board.domain.document.event;

import com.backstone.simple_board.domain.document.entity.OutboxEvent;
import com.backstone.simple_board.domain.document.entity.OutboxStatus;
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

import java.util.List;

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

        for (PendingMessage message : pending) {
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

    /**
     * 2026.12.24
     * <br/>
     * [Test B] 트러블슈팅 정리
     * <br/>
     * 1. markFailed() 상태 전이 및 processedAt 갱신 누락
     * - 기존: 단 1회 실패 시 바로 FAILED로 전환되어 재시도 대상에서 제외되었고, markDone() 시 processedAt 미기록.
     * - 해결: MAX_FAIL_COUNT(3회) 미만에서는 WAITING 상태를 유지하며 failCount 증가/failedAt 기록, 성공 시 processedAt 기록.
     * <br/>
     * 2. MySQL ENUM과 Hibernate 바인딩 타입 불일치
     * - 기존: MySQL status 컬럼이 enum('DONE','FAILED','WAITING')으로 생성되어 Hibernate가 Types#ENUM으로 바인딩.
     * - 해결: @JdbcTypeCode(SqlTypes.VARCHAR)와 columnDefinition = "VARCHAR(20)" 명시 및 ALTER TABLE로 스키마 통일.
     * <br/>
     * 3. Docker 앱 컨테이너(app1, app2)와 테스트 환경의 DB 공유로 인한 이벤트 선점
     * - 현상: 테스트 JVM에서 장애 플래그(simulateBrokerFailure)를 켰음에도 processedAt이 찍힌 채 DONE으로 즉시 전환.
     * - 원인: 동일 MySQL(3307)을 바라보는 simple-board-app-1, app-2의 @Scheduled 릴레이가 WAITING 이벤트를 먼저 폴링해 처리.
     * - 해결: 로컬 테스트 시 앱 컨테이너 중지(docker stop)로 격리. (추후 멀티 인스턴스 환경에서는 FOR UPDATE SKIP LOCKED 등으로 방어 필요)
     */
    @Test
    @DisplayName("[Test B] 브로커 장애 시 OutboxEvent 보존 후, 복구 시 자동 재발행 및 DONE 전환")
    void verifyBrokerFailureRecoveryAndRelay() throws InterruptedException {
        // given: Redis 장애 주입
        outboxEventProcessor.getSimulateBrokerFailure().set(true);

        // [1] when: DB 커밋은 정상 완료
        Long documentId = experimentService.createWithOutbox("복구 테스트 게시글", "글 내용입니다.", false);
        OutboxEvent failedPost = outboxEventRepository.findAll().getFirst();
        log.info("[Test B 장애 이전] status: {}, failCount: {}, failedAt: {}, processedAt: {}",
                failedPost.getStatus(),
                failedPost.getFailCount(),
                failedPost.getFailedAt(),
                failedPost.getProcessedAt());
        Thread.sleep(1500);     // 1차 폴링 주기가 장애 상태에서 실행하도록 대기

        // [1] then: 장애 중에는 유실되지 않고 WAITING 상태 유지, failureCount 증가, failedAt 기록 확인
        List<OutboxEvent> all = outboxEventRepository.findAll();
        log.info("[Test B 장애 이후] 전체 Outbox 개수: {}", all.size());
        OutboxEvent failedOnce = all.getFirst();

        log.info("[Test B 장애 이후] eventId: {}, status: {}, failCount: {}, failedAt: {}, processedAt: {}",
                failedOnce.getId(),
                failedOnce.getStatus(),
                failedOnce.getFailCount(),
                failedOnce.getFailedAt(),
                failedOnce.getProcessedAt());

        assertThat(failedOnce.getStatus()).isEqualTo(OutboxStatus.WAITING);
        assertThat(failedOnce.getFailCount()).isGreaterThan(0);
        assertThat(failedOnce.getFailedAt()).isNotNull();
        assertThat(streamConsumer.getProcessedCounter().get()).isEqualTo(0);

        // [2] when: 브로커 장애 복구 후 다음 폴링 주기 대기
        outboxEventProcessor.getSimulateBrokerFailure().set(false);
        Thread.sleep(2000);

        // [2] then: 자동 재발행 성공 -> DONE 갱신, processedAt 기록, 최종 알림 1건 발송 확인
        OutboxEvent doneEvent = outboxEventRepository.findAll().getFirst();
        int notifiedCount = streamConsumer.getProcessedCounter().get();
        log.info("[Test B 복구 이후] documentId: {}, status: {}, failCount: {}, processedAt: {}, 알림 발송 횟수: {}",
                documentId,
                doneEvent.getStatus(),
                doneEvent.getFailCount(),
                doneEvent.getProcessedAt(),
                notifiedCount);

        assertThat(doneEvent.getStatus()).isEqualTo(OutboxStatus.DONE);
        assertThat(doneEvent.getProcessedAt()).isNotNull();
        assertThat(notifiedCount).isEqualTo(1);
    }

    @Test
    @DisplayName("[Test C] 릴레이 중복 발행 시 컨슈머 SETNX(set if not exist) 멱등성 방어로 최종 알림 1건 유지")
    void verifyConsumerIdempotencyOnDuplicateRelay() throws InterruptedException {
        // given: XADD 성공 직후 markDone() 실패(DB 갱신 장애) 주입
        outboxEventProcessor.getSimulateMarkDoneFailure().set(true);

        // [1] when: 게시글 저장 및 1차 폴링 대기(XADD 성공 -> 컨슈머 1차 처리 -> markDone 실패로 WAITING 유지)
        Long documentId = experimentService.createWithOutbox("멱등성 테스트 계시글", "글 내용 입니다.", false);
        Thread.sleep(1500);

        // [1] then: XADD 성공했으나, DB는 아직 WAITING 유지, failCount 증가, 컨슈머 알림은 이미 1건 발송됨
        OutboxEvent waitingEvent = outboxEventRepository.findAll().getFirst();
        log.info("[Test C 1차 실패 이후] status: {}, failCount: {}, processedAt: {}, 알림 발송 횟수: {}",
                waitingEvent.getStatus(),
                waitingEvent.getFailCount(),
                waitingEvent.getProcessedAt(),
                streamConsumer.getProcessedCounter().get());

        // [2] when: DB 장애 복구 후 다음 폴링 주기 대기(동일 messageId로 2차 XADD 중복 발행)
        outboxEventProcessor.getSimulateMarkDoneFailure().set(false);
        Thread.sleep(2000);

        // [2] then: Outbox는 DONE으로 정상 갱신, failCount 유지, 컨슈머 멱등성 방어로 최종 알림은 여전히 1건
        OutboxEvent doneEvent = outboxEventRepository.findAll().getFirst();
        int notifiedCount = streamConsumer.getProcessedCounter().get();
        log.info("[Test C 복구 이후] documentId: {}, status: {}, failcount: {}, processedAt: {}, 최종 알림 발송 횟수: {}",
                documentId,
                doneEvent.getStatus(),
                doneEvent.getFailCount(),
                doneEvent.getProcessedAt(),
                notifiedCount);

        assertThat(doneEvent.getStatus()).isEqualTo(OutboxStatus.DONE);
        assertThat(doneEvent.getProcessedAt()).isNotNull();
        assertThat(notifiedCount).isEqualTo(1);
    }

}