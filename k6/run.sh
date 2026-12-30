#!/bin/bash
# 스크립트 하나를 여러 번 돌리고, 돌릴 때마다 DB에서 좌석이 두 번 팔리지 않았는지 확인한 뒤 회차를 초기화한다.
# 사용법: SEATS=500 PEOPLE=100 [QUEUE=on|off] [RUNS=4] k6/run.sh hold-capacity.js
# 앱을 띄운 뒤 첫 실행은 느리므로 RUNS=4로 돌리고 첫 번째를 버린다.
set -uo pipefail
cd "$(dirname "$0")/.."

script=$1
seats=${SEATS:?} people=${PEOPLE:?} queue=${QUEUE:-} runs=${RUNS:-4}
log=$(mktemp -d)
reset_url="http://localhost:8080/api/test/schedules/$seats/reset"

command -v jq >/dev/null || { echo "jq가 없다. 설치한 뒤 다시 돌린다 (brew install jq)"; exit 1; }

# 원인을 볼 수 있게 회차를 초기화하지 않고 끝낸다.
fail() {
	echo "실패: $1 (기록: $log)"
	echo "원인을 본 뒤 회차를 초기화한다. 앱을 끄기 전에 한다: curl -X POST $reset_url"
	exit 1
}

for run in $(seq 1 "$runs"); do
	docker run --rm -e SEATS="$seats" -e PEOPLE="$people" -e QUEUE="$queue" -v "$PWD/k6:/scripts:ro" \
		grafana/k6:2.3.0 run --quiet "/scripts/$script" >"$log/$run.out" 2>"$log/$run.err"
	code=$?
	result=$(grep '^RESULT ' "$log/$run.out" | cut -d' ' -f2-)
	echo "${run}번째 $result"
	if [ $code -ne 0 ] || [ -z "$result" ]; then
		tail -5 "$log/$run.err"
		fail "k6가 끝까지 돌지 못했다 (종료 코드 $code)"
	fi

	db=$(docker compose exec -T mysql mysql -ustage -pstage stage --init-command="SET @schedule_id=$seats" -N \
		<k6/check.sql 2>"$log/$run.db.err")
	if [ -z "$db" ]; then
		tail -3 "$log/$run.db.err"
		fail "DB를 읽지 못했다"
	fi
	read -r reserved double_reserved double_held held approved refunded <<<"$db"
	echo "      DB: 예매 $reserved, 예매가 둘인 좌석 $double_reserved, 선점이 둘인 좌석 $double_held, 잡힌 좌석 $held, 승인된 결제 $approved, 환불 $refunded"

	k6_reserved=$(jq '.reserved // 0' <<<"$result")
	k6_held=$(jq '.held // .reserved // 0' <<<"$result")
	[ "$double_reserved" = 0 ] && [ "$double_held" = 0 ] || fail "두 번 팔린 좌석이 있다"
	[ "$refunded" = 0 ] || fail "환불된 결제가 있다"
	# 예매(queue-compare), 잡은 좌석(hold-capacity), 좌석 현황을 본 사람(seat-list) 가운데 스크립트가 세는 것
	succeeded=$(jq '.reserved // .held // .listed' <<<"$result")
	[ "$succeeded" -gt 0 ] || fail "성공한 사람이 한 명도 없다. 아무것도 확인하지 못했다"
	# k6가 성공 응답을 받은 예매와 좌석은 오류가 있든 없든 DB에 있어야 한다
	[ "$reserved" -ge "$k6_reserved" ] && [ "$held" -ge "$k6_held" ] || fail "k6가 성공으로 센 것이 DB에 없다"
	# 시간이 다 되어 k6가 중간에 끊은 사람은 어디에도 세지지 않는다. 오류가 난 사람은 오류를 한 건 이상 남긴다
	errors=$(jq '.serverError + .noResponse + .unexpected' <<<"$result")
	finished=$((succeeded + $(jq '.gaveUp // 0' <<<"$result")))
	[ $((finished + errors)) -ge "$people" ] || fail "${people}명 중 ${finished}명만 끝까지 했다 (오류 ${errors}건)"
	# 응답을 못 받은 요청이 있으면 서버는 처리했는데 k6는 모를 수 있다. 오류가 하나도 없을 때만 수가 꼭 같은지 본다
	if [ "$errors" = 0 ]; then
		[ "$reserved" = "$k6_reserved" ] && [ "$approved" = "$k6_reserved" ] || fail "k6가 센 예매 ${k6_reserved}건과 DB가 다르다"
		[ "$held" = "$k6_held" ] || fail "k6가 센 잡힌 좌석 ${k6_held}개와 DB가 다르다"
	else
		echo "      오류 ${errors}건이 있어 k6와 DB의 수가 꼭 같은지는 보지 않았다"
	fi

	curl -fsS -X POST "$reset_url" || fail "회차를 초기화하지 못했다"
done
