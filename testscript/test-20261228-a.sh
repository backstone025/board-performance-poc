# 실행 방법
# 1. 실행 권한 부여
# export MYSQL_ROOT_PASSWORD=비번 입력
# chmod +x ./testscript/test-20261228-a.sh
#
# 2. CDC 모드 측정
# ./testscript/test-20261228-a.sh cdc 10 20
#
# 3. Poling 모드 측정(사전에 debezium 중지, outbox.relay.enabled=true로 변환할 것)
# docker-compose stop debezium
# application.yaml에서 outbox.relay.enabled=true 설정
# ./testscript/test-20261228-a.sh polling 10 20

#!/usr/bin/env bash
set -euo pipefail

MODE="${1:-cdc}"              # cdc 또는 polling
IDLE_SECONDS="${2:-10}"       # 유휴 Com_select 측정 시간(초)
COUNT="${3:-20}"              # 본 측정 INSERT 건수
DB_CONTAINER="simple-board-db"
APP_CONTAINER="simple-board-app-1"
DB_NAME="simple_board"
MYSQL_PWD="${MYSQL_ROOT_PASSWORD:?MYSQL_ROOT_PASSWORD 환경변수를 설정하세요}"

get_com_select() {
  docker exec -e MYSQL_PWD="$MYSQL_PWD" "$DB_CONTAINER" \
    mysql -u root -N -e "SHOW GLOBAL STATUS LIKE 'Com_select';" | awk '{print $2}'
}

echo "=== [Test A] MODE=$MODE | IDLE=${IDLE_SECONDS}s | COUNT=${COUNT} ==="

# 1. 유휴 상태 Com_select 증가량 측정
BEFORE_IDLE=$(get_com_select)
sleep "$IDLE_SECONDS"
AFTER_IDLE=$(get_com_select)
# get_com_select 호출 자체로 증가하는 1건을 보정
IDLE_DELTA=$((AFTER_IDLE - BEFORE_IDLE - 1))
echo "[1] 유휴 상태 ${IDLE_SECONDS}초 동안 Com_select 증가: ${IDLE_DELTA}건"

# 2. 테스트용 INSERT N건 발행 (NOW(3)로 ms 단위 기록)
START_DOC_ID=5000
START_TIME=$(date -u +"%Y-%m-%dT%H:%M:%SZ")

for i in $(seq 1 "$COUNT"); do
  DOC_ID=$((START_DOC_ID + i))
  docker exec -e MYSQL_PWD="$MYSQL_PWD" "$DB_CONTAINER" \
    mysql -u root "$DB_NAME" -e "
      INSERT INTO outbox_event (message_id, message_type, payload, status, fail_count, occurred_at)
      VALUES (
        UUID(),
        'DOCUMENT_CREATED',
      CONCAT(
        '{\"eventId\":\"', UUID(),
        '\",\"documentId\":', ${DOC_ID},
        ',\"title\":\"${MODE}-${i}\"',
        ',\"occurredAt\":\"', DATE_FORMAT(NOW(3), '%Y-%m-%dT%H:%i:%s.%fZ'), '\"}'
      ),
      'WAITING', 0, NOW(3)
      );
     "
done

echo "[2] INSERT ${COUNT}건 완료. 컨슈머 처리 대기(5초)..."
sleep 5

# 3. 앱 로그에서 방금 실행한 Latency 값만 추출 후 통계 계산 (min / avg / p95 / max)
LATENCIES=$(docker logs --since "$START_TIME" "$APP_CONTAINER" 2>&1 \
  | grep "메시지 수신" \
  | sed -n 's/.*Latency: \([0-9]*\)ms.*/\1/p')

ACTUAL_COUNT=$(echo "$LATENCIES" | sed '/^$/d' | wc -l | tr -d ' ')
echo "[3] 수신 확인 건수: ${ACTUAL_COUNT}/${COUNT}"

if [ "$ACTUAL_COUNT" -eq 0 ]; then
  echo "수신된 Latency 로그가 없습니다. 앱 로그를 확인하세요."
  exit 1
fi

echo "$LATENCIES" | sed '/^$/d' | sort -n | awk '
  { a[NR] = $1; sum += $1 }
  END {
    min = a[1];
    max = a[NR];
    avg = sum / NR;
    p95_idx = int((NR * 95 + 99) / 100);
    if (p95_idx < 1) p95_idx = 1;
    if (p95_idx > NR) p95_idx = NR;
    p95 = a[p95_idx];
    printf "[4] Latency 통계 (ms) -> min: %d | avg: %.1f | p95: %d | max: %d\n", min, avg, p95, max;
  }
'