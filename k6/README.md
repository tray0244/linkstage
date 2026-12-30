# k6 부하 측정

| 스크립트 | 무엇을 재나 | 대기열 |
|---|---|---|
| `hold-race.js` | 500명이 50석을 동시에 잡아도 같은 좌석이 두 번 잡히지 않는가 | 끔 |
| `hold-capacity.js` | 동시에 몇 명까지 좌석 잡기 p99가 2초 안인가 (정원 정하기) | 끔 |
| `seat-list.js` | 정원만큼의 사람이 동시에 좌석 현황을 열 때 얼마나 걸리나 | 상관없음 |
| `queue-compare.js` | 정원보다 많은 사람이 몰렸을 때 대기열이 있고 없고의 차이 | 켬, 끔 |

토스는 가짜로 바꾸고 잰다. k6는 토스 결제창을 누를 수 없다. 앱, MySQL, Redis, k6를 컴퓨터 한 대에서 함께 돌린다.

## 준비

레포 루트에서 실행한다. Java 21, Docker, `jq`가 필요하다.

먼저 MySQL과 Redis를 띄우고 앱의 jar를 만든다.

```bash
docker compose up -d
./gradlew bootJar
```

앱은 다른 터미널에서 jar로 띄운다. 처음 띄울 때 테이블이 만들어진다. `bootRun`은 시작을 빠르게 하려고 최적화를 줄이므로 재는 데 쓰지 않는다.

```bash
# 대기열을 끄고 잴 때
APP_QUEUE_ENABLED=false TOSS_VERIFICATION_VERSION=true java -jar build/libs/stage-0.1.0-SNAPSHOT.jar

# 대기열을 켜고 잴 때
APP_QUEUE_ENABLED=true TOSS_VERIFICATION_VERSION=true java -jar build/libs/stage-0.1.0-SNAPSHOT.jar
```

앱이 뜬 뒤에 회원과 회차를 넣는다. 한 번만 하면 된다.

```bash
docker compose exec -T mysql mysql -ustage -pstage stage < k6/members.sql
docker compose exec -T mysql mysql -ustage -pstage stage < k6/schedules.sql
```

- `members.sql`은 회원 1~10,000번을, `schedules.sql`은 재는 회차 네 개를 넣는다. 여러 번 실행해도 결과가 같다.
- 회차 번호가 좌석 수와 같다: 50, 500, 3000, 10000. 시드의 1·2번 회차는 쓰지 않는다.

정원은 앱이 회차 좌석 수의 10퍼센트로 정한다. 150명보다 작으면 150명, 750명보다 크면 750명이다. 다른 정원으로 재려면 `APP_QUEUE_MINCAPACITY`와 `APP_QUEUE_MAXCAPACITY`를 같은 수로 준다.

| 회차 | 정원 | 비교할 때 몰리는 사람 (`PEOPLE`) |
|---|---|---|
| 500석 | 150명 | 750명 (5배) |
| 3,000석 | 300명 | 1,500명 (5배) |
| 10,000석 | 750명 | 1,500명 (2배) |

10,000석에 3,750명(5배)은 컴퓨터 한 대에서 값이 크게 흔들려 재지 않는다.

`TOSS_VERIFICATION_VERSION`은 돈을 내지 않고 예매되게 하는 스위치다. `.env`에 적지 않고 잴 때만 켠다.

## 재기

`run.sh`가 스크립트를 네 번 돌린다. 앱을 띄운 뒤 첫 실행은 느리므로 버리고, 나머지 세 번을 적는다.

```bash
# 정원 정하기. PEOPLE을 100, 200, 500, 1000으로 늘린다
SEATS=500 PEOPLE=100 k6/run.sh hold-capacity.js

# 좌석 현황
SEATS=10000 PEOPLE=750 k6/run.sh seat-list.js

# 대기열 비교. 앱도 같은 스위치로 띄워 둔다
SEATS=10000 PEOPLE=1500 QUEUE=on k6/run.sh queue-compare.js
```

돌릴 때마다 `run.sh`가 하는 일:

1. k6를 돌리고 결과 한 줄을 보여 준다.
2. DB에서 예매나 선점이 둘인 좌석, 환불된 결제가 있는지 센다. 있으면 멈춘다.
3. 성공한 사람이 한 명도 없거나, k6가 성공으로 센 예매와 좌석이 DB에 없으면 멈춘다. 오류가 없었다면 두 수가 꼭 같은지도 본다.
4. 끝까지 하지 못한 사람이 있는지 본다. 시간이 다 되어 k6가 중간에 끊은 사람이 있으면 멈춘다.
5. 회차를 초기화한다. 중간에 멈추면 원인을 볼 수 있게 초기화하지 않고, 초기화하는 명령을 보여 준다. 앱을 끄기 전에 꼭 초기화한다. 가짜로 만든 예매를 남기면 대사 배치가 진짜 토스에서 찾지 못한다.

### 한 사람이 하는 일

- 몇 초에 걸쳐 미리 접속해 두었다가 정해진 시각에 모두 함께 시작한다. 컨테이너에서 한꺼번에 새로 연결하면 Docker Desktop이 일부를 거부하기 때문이다.
- 좌석 하나를 무작위로 고른다. 이미 잡힌 좌석이면 다른 좌석으로 최대 10번까지 해 본다.
- `queue-compare.js`에서는 줄을 서고 2초마다 순번을 묻는다. 좌석을 잡으면 쉬지 않고 결제한다. 못 잡으면 예매 페이지에서 나간다.
- 순번이 30초 동안 그대로면 줄이 멈춘 것으로 보고 k6를 실패로 끝낸다.

### 결과 읽기

시간은 밀리초다.

| 값 | 뜻 |
|---|---|
| `holdP99` | 응답을 받은 좌석 잡기 요청의 99%가 이 시간 안에 끝났다. 초기화나 다른 요청은 섞이지 않는다 |
| `waitMed`, `waitP99`, `waitMax` | 줄 서기를 누른 때부터 입장한 것을 안 때까지. 대기열을 끄면 줄 서기 요청 하나의 시간이다 |
| `listP99` | 200 응답을 받은 좌석 현황 요청의 99%가 이 시간 안에 끝났다. `listed`는 그렇게 받은 사람 수다. `seat-list.js`는 브라우저처럼 압축해서 받는다 |
| `reserved`, `gaveUp` | 예매를 끝낸 사람, 10번 골라도 좌석을 못 잡은 사람 |
| `serverError`, `noResponse`, `unexpected` | 5xx, 응답을 받지 못함, 그 밖에 예상하지 않은 코드 |

- `holdP99`에는 이미 잡힌 좌석이라 거절된 요청(409)과 다시 고른 요청도 들어간다. 모두 몇 번 보냈는지 `holdRequests`를 함께 본다.
- `noResponse`가 0이 아니면 그 실행의 `holdP99`는 쓰지 않는다. 응답을 받지 못한 요청이 빠져서 실제보다 빨라 보인다.
- `listed`가 `PEOPLE`보다 작으면 그 실행의 `listP99`도 쓰지 않는다. 실패한 요청이 모두 빠진다.
- 줄에서 기다리다 오류가 난 사람은 기다린 시간에 들어가지 않는다.
- 기다린 시간은 실제보다 짧다. 사람은 결제에 몇 분이 걸리지만 k6는 쉬지 않고, 줄에서 창을 닫는 사람도 없다.
- `queue-compare.js`는 좌석 현황을 열지 않는다. 좌석 현황은 `seat-list.js`로 따로 잰다.

## 초과판매 확인 (`hold-race.js`)

500명이 회차 50(좌석 50)에 각자 한 번씩 거의 동시에 좌석 잡기를 보낸다. 앱은 대기열을 끄고 띄운다.

| SCENARIO | 요청 | 합격 기준 |
|---|---|---|
| `multi` | 사람마다 서로 다른 무작위 1~4석 | 잡힌 좌석 ≤ 50 |
| `same` | 500명 모두 같은 1석 | 잡힌 좌석 정확히 1 |

```bash
docker run --rm -e SCENARIO=multi -v "$PWD/k6:/scripts" grafana/k6:2.3.0 run /scripts/hold-race.js
```

| 지표 | 뜻 |
|---|---|
| `status_201` / `status_409` | 잡기 성공 / 이미 잡힌 좌석 |
| `status_5xx`, `status_other` | 서버 오류 / 그 밖의 응답. 둘 다 0이어야 한다. 대기열이 켜져 있으면 403이 `status_other`에 잡힌다 |
| `seats_held` | 201 응답으로 잡힌 좌석 수의 합계 |

### 실행 뒤 확인 (k6 실행 뒤 10분 안에)

선점은 10분 뒤 Redis에서 저절로 풀린다. 그 뒤에는 Redis와 DB를 비교할 수 없으므로 10분 안에 확인한다.

```bash
# ① 같은 좌석에 HOLDING 기록이 2개 이상인 줄 → 0줄
docker compose exec -T mysql mysql -ustage -pstage stage -e "
SELECT sh.schedule_seat_id, COUNT(*) AS c
FROM seat_hold sh JOIN hold_group g ON g.id = sh.hold_group_id
WHERE g.schedule_id = 50 AND g.status = 'HOLDING'
GROUP BY sh.schedule_seat_id HAVING c > 1;"

# ② HOLDING 좌석 수 → multi는 50 이하, same은 정확히 1
docker compose exec -T mysql mysql -ustage -pstage stage -e "
SELECT COUNT(DISTINCT sh.schedule_seat_id) AS holding_seats
FROM seat_hold sh JOIN hold_group g ON g.id = sh.hold_group_id
WHERE g.schedule_id = 50 AND g.status = 'HOLDING';"

# ③ Redis에서 HELD 상태인 좌석 키 수
docker compose exec -T redis redis-cli EVAL "local n=0 for _,k in ipairs(redis.call('KEYS', ARGV[1])) do local v=redis.call('GET', k) if v and string.sub(v, 1, 5) == 'HELD:' then n = n + 1 end end return n" 0 'schedule_seat:{50}:*'
```

④ k6의 `seats_held` = ②의 좌석 수 = ③의 키 수. 셋 중 하나라도 다르면 합격 기준을 못 지킨 것이다.

③은 `KEYS`를 쓴다. 회차 50의 좌석 키는 50개뿐이라 로컬 확인용으로는 괜찮다. 운영 Redis에서는 쓰지 않는다.

## 주의

- k6 결과 파일은 레포에 올리지 않는다.
- 결과를 적을 때 컴퓨터 사양과 "앱을 띄운 뒤 몇 번째 실행"인지 함께 적는다.
