package com.backstone.simple_board.domain.document.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

@Entity
@Table(
        name = "outbox_event",
        indexes = {
                @Index(name = "idx_outbox_status_id", columnList = "status, id")    // 복합 인덱스 추가
        }
)
@Getter
@NoArgsConstructor
public class OutboxEvent {
    private static final int MAX_FAIL_COUNT = 3;

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, unique = true, length = 36)
    private String messageId;               // 메시지 고유 아이디

    @Column(nullable = false, length = 100)
    private String messageType;

    @Lob
    @Column(nullable = false, columnDefinition = "LONGTEXT")
    private String payload;                 // JSON 직렬화된 이벤트 본문

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private OutboxStatus status;            // 이벤트 처리 상태(WAITING, DONE, FAILED)

    @Column(nullable = false)
    private int failCount;                  // 실패 횟수

    @Column(nullable = false)
    private LocalDateTime occurredAt;       // 메시지 발생 시간

    private LocalDateTime processedAt;      // 메시지 처리 시간

    private LocalDateTime failedAt;         // 마지막 실패 시간

    public static OutboxEvent create(String messageId, String messageType, String payload){
        OutboxEvent outboxEvent = new OutboxEvent();
        outboxEvent.messageId = messageId;
        outboxEvent.messageType = messageType;
        outboxEvent.payload = payload;
        outboxEvent.status = OutboxStatus.WAITING;
        outboxEvent.failCount = 0;
        outboxEvent.occurredAt = LocalDateTime.now();
        return outboxEvent;
    }

    public void markDone(){
        this.status = OutboxStatus.DONE;
    }

    public void markFailed(){
        this.status = OutboxStatus.FAILED;
    }
}
