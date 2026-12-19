# K-PASS — 공연 예매 · 결제 플랫폼 (Backend)

공연 정보 조회부터 좌석 예매, 결제 승인, AWS 배포까지 직접 구현하며 마주한 동시성·트랜잭션·조회 성능·메모리 한계 문제를 테스트와 수치로 확인하고 개선한 Spring Boot 백엔드 프로젝트입니다.

---

## 1. 핵심 개선 결과 요약

| 검증 항목 | 발견한 문제 | 해결 방법 | 검증 결과 |
| :--- | :--- | :--- | :--- |
| **결제 부하 처리** (k6) | 외부 결제 API 대기 중 DB 커넥션을 점유해 풀 고갈 발생 (실패율 40%) | 외부 API 호출을 트랜잭션 밖으로 분리 (`TransactionTemplate`) | 실패율 **40% → 0%**, 초당 성공 처리량 **3.31배** (`9.19 → 30.42 req/s`) |
| **공연 조회 성능** (`EXPLAIN ANALYZE`) | 5만여 건 데이터에 보조 인덱스가 없어 Full Scan + 정렬 발생 (`56.4ms` / `35.4ms`) | 조회 조건과 정렬 순서에 맞춘 복합 인덱스 2종 추가 | 지역 조회 **98.6% 단축** (`0.808ms`), 지도 조회 **90.7% 단축** (`3.28ms`) |
| **예매 · 결제 동시성** (`CountDownLatch`) | 동시 예매 초과 차감, 다건 교차 데드락, 결제 중복 클릭 위험 | 오름차순 `MultiLock` / `SETNX + UUID + Lua` 락 이원화 | 100명 동시 예매 · 50쌍 교차 예매 · 10회 동시 결제 **오류 0건** |
| **EC2 이중화 · OOM 방어** (k6) | `t3.small`(RAM 1.9GiB) 단일 서버에 컨테이너 5개 운영 시 메모리 부족 위험 | Nginx 2대 분산 + JVM 최대 힙 512MB 제한(`-Xmx512m`) + Swap 4GB | VU 50 부하에서 2대 분산 확인, 전 컨테이너 **OOM 강제 종료 0건** |

---

## 2. 기술 스택

| 구분 | 사용 기술 |
| :--- | :--- |
| **Backend** | Java 17, Spring Boot 4.1.2 (Web, Data JPA, Security, Data Redis), Gradle |
| **Query & Auth** | QueryDSL 5.0.0 (`jakarta`), JJWT 0.12.5, Jackson XML (KOPIS 파싱) |
| **DB & Cache** | MySQL 8.0, Redis 7, Redisson 4.8.0 (`RedissonConnectionFactory` 단일 구성) |
| **External API** | Toss Payments API, KOPIS 공연예술통합전산망 API, OAuth2 (Kakao / Naver / Google), Gemini API |
| **Test & Infra** | JUnit 5, Mockito (`@MockitoBean`), `CountDownLatch`, k6, AWS EC2, Docker Compose, Nginx |
| **Frontend (연동)** | React (Vite), Axios |

---

## 3. 시스템 아키텍처

```mermaid
flowchart LR
    Client["Client (React / Vite)"] --> Nginx["Nginx (Reverse Proxy / Round-Robin)"]
    Nginx --> App1["kpass-app-1 (Spring Boot :8080)"]
    Nginx --> App2["kpass-app-2 (Spring Boot :8080)"]
    App1 & App2 --> Redis["Redis (토큰 저장 · 분산락)"]
    App1 & App2 --> MySQL["MySQL (공연 · 예매 · 결제)"]
    App1 & App2 --> Toss["Toss Payments API"]
    App1 & App2 --> KOPIS["KOPIS API (XML 수집)"]
```

- **책임 분리**: 쓰기·분산락·외부 API 연동(`Command`)과 조회(`Query`, QueryDSL DTO Projection)를 분리해 서비스 복잡도와 DB 커넥션 점유 시간을 줄였습니다.
- **다중 서버 인증 일관성**: 서버 2대 구성 시 발생하는 세션 불일치를 막기 위해 Stateless JWT와 Redis(Refresh Token / 로그아웃 블랙리스트) 기반 인증으로 전환했습니다.

---

## 4. 핵심 기능 설계 및 문제 해결

### 1) 결제 외부 API 트랜잭션 분리 및 중복 결제 방지 (`PaymentCommandService`)
- **문제 발견**: 결제 로직을 점검하던 중 외부 토스 승인 API 호출이 `@Transactional` 안에 묶여 있는 것을 확인했습니다. 외부 응답이 1초만 지연돼도 DB 커넥션 풀(10개)이 금방 고갈될 것이라 판단했고, 중복 클릭(따닥)이나 승인 후 DB 저장 실패 시 정합성이 깨질 위험도 있었습니다.
- **해결**
  - **트랜잭션 분리**: 외부 토스 승인 API(`/confirm`)는 트랜잭션 밖에서 호출하고, 예매 확정(`CONFIRMED`)과 영수증 저장 구간만 `TransactionTemplate`으로 짧게 처리했습니다.
  - **2중 멱등성 방어**: 1차로 Redis `SETNX`(TTL 30초, 요청별 `UUID`)로 중복 요청을 즉시 거절(Fail-Fast)하고, 해제 시 Lua Script(`GET` 비교 후 `DEL`)로 다른 요청의 락을 잘못 지우지 않게 했습니다. 2차로 DB `existsByPaymentKey()` 검증과 `UNIQUE` 제약을 적용했습니다.
  - **보상 취소**: PG 승인 이후 DB 저장 중 예외가 발생하면 토스 자동 취소 API를 호출하도록 구현했습니다.

### 2) 예매 동시성 제어 및 교차 데드락 방지 (`ReservationCommandService`)
- **문제 발견**: 인기 공연 예매 시 여러 사용자가 같은 좌석을 동시에 요청하면 재고가 초과 차감될 수 있고, 다건 예매에서 좌석 락 순서가 엇갈리면 데드락이 발생할 수 있었습니다. 또한 기존 코드에서는 취소 로직에 락이 빠져 있고 `@Transactional`과 락을 함께 써 커밋 전에 락이 풀릴 위험이 있었습니다.
- **해결**
  - **목적별 락 이원화**: 결제 중복 클릭은 바로 거절(`SETNX`)해야 하지만, 예매 선점은 요청을 순서대로 처리해야 하므로 대기 기능이 있는 `Redisson MultiLock`을 선택했습니다.
  - **데드락 방지 및 커밋 순서 보장**: 좌석·공연·쿠폰 락 키를 오름차순으로 정렬해 획득하고, `TransactionTemplate`을 락 내부에 배치해 `락 획득 → 트랜잭션 시작 → DB 커밋 → 락 해제` 순서를 지켰습니다.
  - **생성·취소 동일 락 적용**: 예매 생성과 취소(`cancelHoldReservation`) 모두 같은 오름차순 `MultiLock`을 적용하고, `leaseTime`을 고정하지 않아 처리 중 락이 풀리지 않도록 Watchdog 자동 연장을 활성화했습니다.

### 3) 외부 공연 데이터(KOPIS) 대량 수집 안정화 (`PerformanceBO`)
- **문제 발견**: 수만 건의 공연 XML 데이터를 한꺼번에 수집하는 과정에서 외부 서버 보안 정책(WAF)에 걸려 `400` 차단이 발생했고, 중단 후 재실행하면 이미 저장된 데이터까지 다시 요청하는 비효율이 있었습니다.
- **해결**
  - 요청 간 대기(Throttling), 목록·상세 2단계 자동 재시도(Retry), `RestTemplate` 타임아웃(Connect 3초 / Read 5초)을 적용했습니다.
  - `existsByExternalId`(`UNIQUE` 인덱스 단건 조회(1ms 미만))로 이미 저장된 공연은 상세 API를 호출하지 않고 건너뛰도록(Fast-Skip) 구현하고, 저장 시점에만 `TransactionTemplate`을 적용했습니다.
- **결과**: 공연 `51,081건`과 좌석등급 `68,830건` 등 총 **`119,911건`** 데이터를 안정적으로 적재했습니다. (수집 기간 `2023-07-06` ~ `2027-12-31`, 이후 EC2 동기화 기준 공연 `53,468건`)

---

## 5. 단계별 테스트 및 성능 검증 결과

### 1) 단위 테스트 (JUnit 5 + Mockito)
- **범위**: `PaymentCommandServiceTest`, `ReservationCommandServiceTest`, `PerformanceBOTest`, `JwtAuthenticationFilterTest`
- **결과**: **4개 클래스, 13개 테스트 전원 통과 (100%)**
- **검증 내용**: 결제 멱등성 및 PG 승인 실패 시 보상 취소 호출 순서, 예매 락 획득·해제 흐름, KOPIS 재시도·스킵, 로그아웃 토큰 차단 로직 검증.

### 2) 동시성 통합 테스트 (`CountDownLatch`, 실제 MySQL + Redis)
- 별도 DB 커넥션 간 실제 경합을 확인하기 위해 테스트에 `@Transactional`을 붙이지 않고 실행했으며, 결제 테스트는 외부 API만 300ms 지연 Mock으로 교체했습니다.

| 시나리오 | 테스트 조건 | 검증 결과 |
| :--- | :--- | :--- |
| **재고 동시 차감** | 50석 단일 좌석에 100명 동시 예매 | 초과 차감 **0건**, 음수 재고 없음, DB 잔여 재고 일치 |
| **다건 교차 예매** | `(좌석1, 좌석2)` vs `(좌석2, 좌석1)` 50쌍(100건) 동시 요청 | 데드락 **0건**, 예외 0건, 양쪽 좌석 수량 일치 |
| **결제 중복 클릭** | 동일 `orderId` 10회 동시 승인 요청 (지연 300ms) | 승인 **1건** / 차단 **9건** / 외부 API 호출 **1회** / 락 정상 해제 |

### 3) DB 조회 성능 최적화 (MySQL `EXPLAIN ANALYZE`)
- **문제 발견**: 공연 데이터가 5만 건을 넘어가면서 조회 지연을 의심해 실행 계획을 확인한 결과, 보조 인덱스가 없어 매 요청마다 전체 행을 읽고 정렬하는 병목이 있었습니다.
- **설계 기준**: 로컬 MySQL `performance` `51,081건` 중 진행 중 공연(`endDate >= CURDATE()`)이 `624건(약 1.2%)`뿐이라는 데이터 분포를 확인했습니다. B-Tree 인덱스 규칙에 맞춰 동등(=) 조건을 맨 앞에 두고, 진행 중 공연 필터링과 마감 임박순 정렬(ORDER BY endDate, startDate)에 맞춘 복합 인덱스 2종을 추가했습니다.
  - `idx_perf_region_end_start (region, endDate, startDate)`
  - `idx_perf_category_end_start (category, endDate, startDate)`

| 조회 기능 | 측정 항목 | 적용 전 | 적용 후 | 개선 폭 |
| :--- | :--- | :---: | :---: | :---: |
| **지역별 진행 중 공연**<br>`findByRegionCustom` (`SEOUL`, `LIMIT 20`) | 실행 시간<br>비용(Cost)<br>실행 계획 | `56.4ms`<br>`4,766`<br>Full Scan + Filesort | **`0.808ms`**<br>**`108`**<br>**Index range scan** (Filesort 제거) | **98.6% 단축**<br>(약 69.8배) |
| **지도 마커용 공연 조회**<br>`findPerformanceForMap` (`CLASSIC`, 125건) | 실행 시간<br>비용(Cost)<br>실행 계획 | `35.4ms`<br>`4,740`<br>Full Scan (48,748행) + Sort | **`3.28ms`**<br>**`52.9`**<br>인덱스 필터(**133행**) 후 Sort | **90.7% 단축**<br>(약 10.8배) |

- **인덱스를 걸지 않은 구간과 이유**
  - 검색 페이지 전체 목록(`82.5ms`)은 `ORDER BY CASE WHEN ...` 표현식 정렬이라 B-Tree 인덱스를 탈 수 없고, 제목 검색(`31.4ms`)은 컬럼 가공(`LOWER/REPLACE`)과 선행 `%` 검색으로 인덱스가 무력화됩니다. 효과가 없는 인덱스를 추가해 쓰기 비용만 늘리지 않고, 추후 쿼리 분리와 전문 검색(`ngram FULLTEXT`) 도입 과제로 정리했습니다.

### 4) 결제 부하 테스트 — 트랜잭션 분리 전·후 비교 (k6)
- **조건**: Mock Toss API(약 1초 지연), HikariCP `max=10` / `connectionTimeout=3s`, 동시 사용자 `VU 50`, 총 `200건` 결제 요청 (`LOAD_ORDER_1~200`)
- **원인 확인**: 메서드 상단에 `@Transactional`이 붙어 있으면 내부 `TransactionTemplate`이 기존 트랜잭션에 합류해, 외부 API 응답을 기다리는 약 1초 동안 DB 커넥션 10개가 모두 점유되며 3초 타임아웃 실패가 발생했습니다.

| 지표 | 분리 전 (`@Transactional` 포함) | 분리 후 (`TransactionTemplate`만 유지) | 변화 |
| :--- | :---: | :---: | :---: |
| **요청 성공률** | 60.00% (120 / 200) | **100.00% (200 / 200)** | **+40.00%p** |
| **요청 실패율** | 40.00% (80 / 200) | **0.00% (0 / 200)** | **완전 해소** |
| **총 소요 시간** | 13.1s | **6.6s** | **-49.6%** |
| **초당 성공 처리량** | 9.19 req/s | **30.42 req/s** | **3.31배 향상** |
| **응답 시간 (`avg` / `med` / `p95`)** | `3.00s` / `3.12s` / `3.55s` | **`1.58s` / `1.20s` / `2.93s`** | **-47.3% / -61.5% / -17.5%** |

### 5) AWS EC2 이중화 및 메모리 방어 부하 테스트 (k6)
- **환경**: AWS EC2 `t3.small` (2 vCPU, RAM 1.9GiB, **Swap 4.0GiB**), Docker Compose 컨테이너 5개(`nginx`, `app-1`, `app-2`, `mysql`, `redis`), EC2 DB `53,468건`(복합 인덱스 적용), 인스턴스당 **JVM 최대 힙 메모리 512MB 제한(`-Xmx512m`)**
- **조건**: 공연 조회 API 2종(`/closing-soon`, `/search?category=CLASSIC`) 혼합 호출, `VU 50`, `60초` 동안 1대 단독 vs Nginx 2대 분산 비교

| 지표 (VU 50, 60초) | Spring Boot 1대 단독 | Nginx + Spring Boot 2대 | 비고 |
| :--- | :---: | :---: | :--- |
| **총 요청 / 초당 처리량** | 1,507건 (`24.49 req/s`) | 1,481건 (`24.16 req/s`) | 거의 동일 |
| **요청 성공률** | 99.93% (실패 1건) | 99.93% (실패 1건) | 동일 |
| **응답 시간 (`avg` / `med` / `p95`)** | `2.01s` / `1.97s` / `3.40s` | `2.04s` / `2.19s` / `4.05s` | `p95` 소폭 증가 |
| **`app-2` 누적 통신량 (`NET 수신 / 송신`)** | 중지 상태 | **`수신 6.93MB / 송신 9.24MB`** | 전체 응답(16MB) 중 절반 분산 확인 |
| **호스트 Swap 사용량** | `585MiB` | `773MiB` | 부족한 RAM을 Swap이 흡수 |
| **강제 종료 (`OOMKilled` / `Restart`)** | **`0건` / `0회`** | **`0건` / `0회`** | **컨테이너 5개 전원 생존** |

- **결과 분석 및 배운 점**
  - **분산 및 OOM 방어 확인**: RAM 1.9GiB 환경에 컨테이너 5개를 띄우고 동시 50명 부하를 인가해도, JVM 최대 힙 512MB 제한과 Swap 4GB 덕분에 OOM 강제 종료 없이 2대 분산이 정상 동작했습니다.
  - **단일 서버 이중화의 한계 확인**: 물리 서버 1대(2 vCPU)와 단일 MySQL을 공유하다 보니 WAS 컨테이너만 2개로 늘려서는 처리량이 증가하지 않았고, JVM 2대 상주로 Swap 사용이 늘어 하위 5% 응답 속도(`p95`)가 소폭 느려졌습니다. 이를 통해 **단일 서버 내 이중화는 무중단 배포·장애 대응 목적이며, 실제 처리량을 높이려면 WAS와 DB(RDS)를 물리적으로 분리해야 함**을 실측으로 확인했습니다.

---

## 6. 주요 트러블슈팅 및 개선 과제

### 해결한 주요 이슈
| 영역 | 문제 | 해결 |
| :--- | :--- | :--- |
| **보안 / 인증** | `JwtAuthenticationFilter`에 테스트용 백도어 잔존 | 백도어 제거 및 Redis 블랙리스트 기반 로그아웃 차단 정상화 |
| **결제 락 안전성** | 고정 락 값(`"PROCESSING"`), 짧은 TTL(10초), 단순 `DEL`로 타 요청 락 삭제 위험 | TTL 30초 + `UUID` 소유권 확인 + Lua Script 원자적 해제 적용 |
| **부하 테스트 인증** | `SecurityConfig`에 `permitAll()`을 뒀으나 `/mock-toss/confirm` 호출 시 `401` 반환 | `AuthorizationFilter` 앞단의 `JwtAuthenticationFilter`가 `Basic` 헤더를 검사하던 것이 원인 → 테스트 경로만 `shouldNotFilter()` 제외 후 정리 |
| **프론트 · DB 정합성** | Axios 인증 헤더 누락, 오타 컬럼(`memeberId`) 잔존, 로컬/운영 API 주소 혼선 | 인터셉터 헤더 주입, 레거시 컬럼 삭제, `.env.development` 분리 |

### 테스트 과정에서 발견한 추후 개선 과제
- **운영 설정 정비**: EC2 부하 테스트 로그 점검 중 `prod` 프로필에 `ddl-auto: update`와 Hibernate SQL `DEBUG` 로그가 남아 있고, `SCHEDULER_ENABLED=false` 인스턴스에서도 스케줄링 쿼리가 실행되는 점을 확인해 설정 정리 필요.
- **결제 예외 복구 고도화**: PG 승인 직후 DB 저장 전 서버가 강제 종료되는 상황에 대비해 결제 진행 상태 기록 및 주기적 PG 결제 확인(대사) 배치 추가 검토.
- **인프라 및 테스트 환경 분리**: 실제 서비스 확장 시 AWS RDS로 DB 분리 및 WAS 서버 분리 적용, 결제 부하 테스트 시 Mock 서버를 별도 프로세스로 분리해 측정 정확도 개선.

---

## 7. 로컬 실행 방법

민감 정보(DB, JWT, OAuth, Toss, KOPIS, Gemini 키)는 저장소에 포함하지 않고 환경변수로 주입합니다.

- **Redis 실행**: `docker run -d --name kpass-redis -p 6379:6379 redis:7`
- **필수 환경변수**: `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD`, `JWT_SECRET`, `KOPIS_API_KEY`, `TOSS_SECRET_KEY`, `GEMINI_API_KEY` (및 OAuth Client ID/Secret)
- **프론트엔드**: 루트에 `.env.development` 생성 후 `VITE_API_BASE_URL=http://localhost:8080` 설정 (운영 빌드 시 Nginx 프록시 사용)
- **빌드**: `./gradlew bootJar`
