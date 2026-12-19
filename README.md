# K-PASS — 공연 예매 · 결제 플랫폼 (Backend)

> 동시성 제어, 결제 멱등성·보상 트랜잭션, 다중 서버 인증 일관성, 외부 API 연동 안정성 및 대용량 조회·부하 성능 최적화에 초점을 맞춰 설계·리팩토링한 Spring Boot 기반 공연 예매 백엔드 프로젝트입니다.

---

## 1. 기술 스택

| 영역 | 기술 / 버전 |
| :--- | :--- |
| **Language & Runtime** | Java 17, Gradle |
| **Framework** | Spring Boot 4.1.2 (Web, Data JPA, Security, Data Redis) |
| **ORM & Query** | Hibernate / Spring Data JPA, QueryDSL 5.0.0 (`jakarta`) |
| **Auth & Parsing** | JJWT 0.12.5, Jackson Dataformat XML (KOPIS API 파싱) |
| **Database & Cache** | MySQL 8.0 (`mysql-connector-j`), Redis, Redisson 4.8.0 (`redisson-spring-boot-starter`) |
| **External API** | Toss Payments API, KOPIS 공연예술통합전산망 API, OAuth2 (Kakao / Naver / Google) |
| **Test & Load** | JUnit 5, Mockito (`@MockitoBean`), `CountDownLatch`, k6 |
| **Infra** | AWS EC2, Docker, Nginx |
| **Frontend (연동)** | React (Vite), Axios |

> **Redis 커넥션 구성 참고**: `redisson-spring-boot-starter:4.8.0`의 자동 설정(`RedissonAutoConfigurationV4`)을 통해 `RedissonConnectionFactory` 단일 커넥션 팩토리로 `StringRedisTemplate`과 `RedissonClient`를 함께 사용합니다.

---

## 2. 핵심 아키텍처 흐름

```mermaid
flowchart LR
    Client["Client (React/Vite)"] --> Nginx["Nginx (Reverse Proxy)"]
    Nginx --> App1["Spring Boot :8080"]
    Nginx --> App2["Spring Boot :8081"]
    App1 & App2 --> Redis["Redis (RT/BL · MultiLock · 멱등성 키)"]
    App1 & App2 --> MySQL["MySQL (예매 · 결제 · 공연)"]
    App1 & App2 --> Toss["Toss Payments API"]
    App1 & App2 --> KOPIS["KOPIS API (XML 배치/동기화)"]
```

- **계층 및 책임 분리**: `Command`(쓰기·분산락·외부 PG 통신)와 `Query`(QueryDSL DTO Projection 조회)를 분리해 복잡도를 낮추고 DB 커넥션 점유 시간을 최소화했습니다.
- **인증 구조**: Scale-Out(`8080`, `8081`) 환경의 세션 불일치 해결을 위해 Stateless JWT(JJWT 0.12.5) + Redis(`RT:{memberId}`, `BL:{accessToken}`) + `@LoginMember` ArgumentResolver를 적용했습니다.

---

## 3. 핵심 기술 설계 및 의사결정

### ① 목적별 분산락 전략 이원화 (Redisson 단일 팩토리)

| 구분 | 예매 선점 · 취소 (`ReservationCommandService`) | 결제 승인 중복 방지 (`PaymentCommandService`) |
| :--- | :--- | :--- |
| **사용 API** | `RedissonClient` `MultiLock` | `StringRedisTemplate` `SETNX` + `UUID` + Lua Script |
| **동작 방식** | 락 해제 시까지 **Pub/Sub 대기 (줄 세우기)** | 락 선점 시 **즉시 예외 반환 (Fail-Fast)** |
| **선택 이유** | 남은 좌석을 경합 요청 순서대로 안전하게 차감·복구하기 위함 | 결제 따닥(중복 클릭)은 후속 요청을 대기시킬 필요 없이 즉시 거절해야 하기 때문 |

### ② 예매 동시성 제어 (`ReservationCommandService`)
- **문제**: 동시 예매 시 재고 초과 차감, 다건 예매 시 교착 상태(Deadlock), `@Transactional` + 분산락 혼용 시 **커밋 전 락 해제**로 인한 정합성 깨짐 위험.
- **설계**:
  - `Redisson MultiLock`으로 좌석(`lock:seat:`), 단일 공연(`lock:performance:`), 쿠폰(`lock:memberCoupon:`) 키를 **오름차순 정렬**해 획득함으로써 데드락 방지.
  - `@Transactional` 대신 `TransactionTemplate`을 락 내부에 배치해 **`[락 획득 → 트랜잭션 시작 → DB 커밋 완료 → 락 해제]`** 순서 보장.
  - `leaseTime`을 고정하지 않은 `tryLock(5, TimeUnit.SECONDS)`으로 Redisson **Watchdog 자동 연장** 활성화.
  - **예매 생성과 취소(`cancelHoldRservation`) 양쪽에 동일한 오름차순 `MultiLock` 적용** 및 락 밖 스냅샷 조회 → 락 내부 재조회 패턴으로 차감·복구 경합 및 중복 취소 차단.

### ③ 결제 멱등성 및 보상 트랜잭션 (`PaymentCommandService`)
- **문제**: 결제 승인 중복 클릭(따닥)으로 인한 이중 승인, 외부 PG 응답 지연 중 DB 커넥션 장기 점유, PG 승인 후 DB 저장 실패 시 정합성 불일치.
- **설계**:
  - **트랜잭션 밖 외부 API 호출**: 토스 승인 API(`/confirm`)는 DB 트랜잭션 외부에서 호출하고, 확정·영수증 저장 시점에만 `TransactionTemplate`으로 재조회 후 Dirty Checking 수행 (`targetOpt.isEmpty()` 예외 방어 포함).
  - **1차 방어선 (Redis 멱등성 락)**: `SETNX` + TTL 30초 + 요청별 `UUID` 소유권 식별 + **Lua Script(`GET` 비교 후 `DEL`)** 원자적 해제로 만료 후 타 요청의 락 오삭제 원천 차단.
  - **2차 방어선 (DB 중복 검증)**: `existsByPaymentKey()` 검증 및 `UNIQUE` 제약으로 기승인 결제 재처리 차단.
  - **보상 취소**: PG 승인 완료(`tossApproved = true`) 이후 DB 저장 예외 발생 시 토스 자동 취소 API(`/{paymentKey}/cancel`) 호출.

### ④ 외부 API(KOPIS) 대용량 수집 안정화 (`PerformanceBO`)
- **문제**: 수만 건 공연 XML 데이터 수집 중 순간 트래픽 폭증으로 WAF(`400 Request Blocked`) 차단 발생, 외부 API 호출과 DB 트랜잭션 결합 위험.
- **설계**:
  - `jackson-dataformat-xml` 기반 XML 파싱, 안전 대기(Throttling) 및 목록/상세 **2단계 자동 재시도(Retry)** 적용.
  - `existsByExternalId` 사전 조회 기반 **멱등성 Fast-Skip**으로 재실행 시 이미 적재된 데이터 스킵 (`UNIQUE` 인덱스 `0ms` 사전 조회 확인).
  - `@Transactional` Self-Invocation을 제거하고 `TransactionTemplate`으로 저장 시점만 트랜잭션 처리, `RestTemplate`에 **Connect 3초 / Read 5초 타임아웃** 부여.
  - **실제 적재 규모**: 공연(`performance`) **51,081건** + 좌석등급(`performanceseatprice`) **68,830건** = **총 119,911건** (수집 기간 `2023-07-06` ~ `2027-12-31`).

### ⑤ 인증 · 회원 · QueryDSL · 예외 처리 구조 개선
- **QueryDSL 5.0 빌드 분리**: QClass 생성 경로를 `src/main/generated`로 고정하고 `clean` 태스크에서 자동 삭제되도록 구성, 조회 쿼리는 DTO Direct Projection + 조인 제거 `countQuery`로 분리.
- **OAuth2 확장성**: `OAuthService` 전략 패턴 + `OAuthUserInfoDto` 단일화로 Provider 추가 시 Controller 수정 최소화, `isRegistered` 기반 2단계 회원가입(계좌번호 등록) 구현.
- **SRP & 표준 예외**: `MemberValidator` 분리(이메일·닉네임 단건 `existsBy...` 검증으로 `NonUniqueResultException` 차단), `ErrorCode` + `BusinessException` + `GlobalExceptionHandler`로 JSON 에러 응답 규격 통일.

---

## 4. 트러블슈팅 요약

| 구분 | 핵심 문제 | 해결 조치 |
| :--- | :--- | :--- |
| **보안 / 인증** | `JwtAuthenticationFilter` 내 테스트용 백도어 잔존 | 백도어 제거, Redis 블랙리스트 기반 로그아웃 토큰 차단 정상화 |
| **Scale-Out** | 다중 인스턴스(`8080`/`8081`) 세션 불일치 | Stateless JWT + Redis(RT/블랙리스트) + `@LoginMember` 전환 |
| **결제 안정성** | 고정 락 값(`"PROCESSING"`), 짧은 TTL(10초), 무조건 `DEL` 오삭제 위험 | TTL 30초 + `UUID` 소유권 + Lua Script 원자적 해제 + `finally` 예외 격리 |
| **예매 동시성** | 취소 로직 락 누락, 고정 `leaseTime=3초`, `finally` 무방비 해제 | 생성·취소 동일 오름차순 `MultiLock`, Watchdog 활성화, `isLocked` 안전 해제 |
| **외부 API / 트랜잭션** | `PerformanceBO` 저장 누락, Self-Invocation, 타임아웃 부재 | `TransactionTemplate` 분리, `save()` 복구, Connect 3초 / Read 5초 설정 |
| **KOPIS WAF** | 대량 수집 중 WAF 차단 및 중단 | Throttling + 2단계 Retry + `existsByExternalId` Fast-Skip |
| **DB 조회 병목** | `performance` 보조 인덱스 부재로 Full Scan + Filesort (`56.4ms` / `35.4ms`) | 복합 인덱스 2종 추가 → `0.808ms` / `3.28ms` 단축 |
| **부하 테스트 인증** | `SecurityConfig` `permitAll()`에도 `/mock-toss/confirm` 호출 시 `401` 반환 (`Basic` 헤더가 `JwtAuthenticationFilter`에서 차단) | `shouldNotFilter()`에 `/mock-toss/` 경로 제외 추가 (운영 프로필 분리 과제 기록) |
| **결제 커넥션 고갈** | 외부 `@Transactional`에 `TransactionTemplate`이 합류하며 PG 응답 대기 동안 HikariCP 풀(10) 고갈 (실패율 **40%**) | 외부 `@Transactional` 제거로 PG 호출·DB 저장 분리 → 실패율 **0%**, Goodput **3.31배 ↑** |
| **테스트 환경 호환** | Spring Boot 4.1.2 환경 `TestController` 빈 주입 실패 및 `@MockBean` 제거 | `Environment` 포트 조회로 변경, `@MockitoBean` 전환, 테스트 픽스처 `NOT NULL` 정합성 보완 |
| **프론트 / 스키마** | Axios 헤더 누락, `memeberId` 오타 컬럼, 로컬/운영 `baseURL` 혼선 | 인터셉터 헤더 주입, 레거시 컬럼 `DROP`, `.env.development` 분리 |

---

## 5. 품질 검증 및 성능 개선 결과

### 로드맵 현황

| 단계 | 검증 항목 | 상태 | 산출물 / 결과 |
| :---: | :--- | :---: | :--- |
| **1단계** | 코드 검증 · 버그 수정 (보안, 락, 트랜잭션) | ✅ 완료 | 리팩토링 커밋 + `TROUBLESHOOTING.md` |
| **2단계** | JUnit 5 + Mockito 단위 테스트 | ✅ 완료 | 4개 클래스 **13 / 13 통과 (100%)** |
| **3단계** | 동시성 통합 테스트 (`CountDownLatch`) | ✅ 완료 | 실제 MySQL + Redis 3종 시나리오 **오류 0건 통과** |
| **4단계** | MySQL `EXPLAIN ANALYZE` 인덱스 튜닝 | ✅ 완료 | **119,911건** 기준 조회 속도 **최대 98.6% ↓ (69.8배)** |
| **5단계** | k6 부하 테스트 (트랜잭션 분리 전·후 비교) | ✅ 완료 | 실패율 **40% → 0%**, Goodput **3.31배 ↑**, 중앙값 **61.5% ↓** |

### ① 2단계: JUnit 5 + Mockito 단위 테스트
- **대상 클래스 (총 13 tests / 0 failures / 100%)**: `PaymentCommandServiceTest`, `ReservationCommandServiceTest`, `PerformanceBOTest`, `JwtAuthenticationFilterTest`
- **주요 검증**: 결제 멱등성·PG 승인 실패 후 보상 취소 호출 순서(`InOrder`), 예매 `MultiLock` 경합·취소 흐름, `PerformanceBO` 재시도·Fast-Skip, JWT 블랙리스트 차단.

### ② 3단계: `CountDownLatch` 동시성 통합 테스트 (실제 MySQL + Redis)
- `@SpringBootTest` 환경에서 `@Transactional` 미적용(별도 DB 커넥션 정합성 검증)으로 실행, 결제 외부 `RestClient`만 `@MockitoBean`(300ms 지연)으로 교체해 경합을 재현했습니다.

| 테스트 시나리오 | 테스트 조건 | 검증 결과 (`assert` 통과) |
| :--- | :--- | :--- |
| **재고 동시성 (`ReservationConcurrencyTest`)** | 50석 단일 좌석에 **100명 동시 예매** | **초과 차감 0건**, 음수 재고 없음, `초기재고 - 성공건수 = DB잔여재고` 일치 |
| **교차 예매 (`ReservationConcurrencyTest`)** | `(좌석1, 좌석2)` vs `(좌석2, 좌석1)` **50쌍(100건) 동시 요청** | **데드락 0건**, 예기치 않은 예외 0건, 양쪽 좌석 차감 정합성 일치 |
| **결제 멱등성 (`PaymentIdempotencyTest`)** | 동일 `orderId` **10회 동시 결제 승인** (PG 300ms 지연) | 승인 **1건** / 차단 **9건** / 토스 API 호출 **1회** / DB 영수증 증가 **1건** / 상태 `CONFIRMED` / Redis 락 잔존 **`false`** |

### ③ 4단계: MySQL `EXPLAIN ANALYZE` 쿼리 성능 최적화

- **데이터 규모 및 분포**: `performance` **51,081건** (`2023-07-06` ~ `2027-12-31`), `performanceseatprice` **68,830건** (총 **119,911건**), `reservation` 21건, `payment` 11건, `member` 3건
  - 진행 중 공연(`endDate >= CURDATE()`, `2026-12-18` 기준): **624건 (약 1.2%)**
  - 지역 분포: `SEOUL` 23,625 / `OTHER` 17,510 / `GYEONGGI` 6,838 / `BUSAN` 3,108
  - 카테고리 분포: `CLASSIC` 17,903 / `CONCERT` 15,406 / `THEATER` 7,384 / `MUSICAL` 7,206 / `KOREAN_MUSIC` 3,182
- **추가한 복합 인덱스**:
  - `idx_perf_region_end_start` on `performance (region, endDate, startDate)`
  - `idx_perf_category_end_start` on `performance (category, endDate, startDate)`

| 조회 기능 (메서드) | 지표 | Before (인덱스 없음) | After (복합 인덱스) | 개선 폭 |
| :--- | :--- | :---: | :---: | :---: |
| **지역별 진행 중 공연**<br>`findByRegionCustom` (`SEOUL`, `LIMIT 20`) | 실행 시간<br>Cost<br>실행 계획 | `56.4ms`<br>`4,766`<br>Full Scan (추정 48,748행) + Filesort | **`0.808ms`**<br>**`108`**<br>**Index range scan** (Filesort 제거) | **98.6% ↓ (69.8배)**<br>97.7% ↓ |
| **지도 마커용 공연 조회**<br>`findPerformanceForMap` (`CLASSIC`, 125건) | 실행 시간<br>Cost<br>실행 계획 | `35.4ms`<br>`4,740`<br>Full Scan (추정 48,748행) + Sort | **`3.28ms`**<br>**`52.9`**<br>인덱스 필터(추정 **133행**) 후 Sort | **90.7% ↓ (10.8배)**<br>98.9% ↓<br>스캔 추정 **99.7% ↓** |
| **KOPIS Fast-Skip**<br>`externalId = 'KOPIS_PF249780'` | 실행 시간<br>실행 계획 | — | **`0ms`**<br>`Rows fetched before execution` | `UNIQUE` 인덱스 검증 |
| **만료 예매 정리 스케줄러**<br>`status = 'PENDING' AND expiredAt < NOW()` | 실행 계획 | — | **`Index range scan`**<br>(`idxReservationStatusExpired`) | 기존 복합 인덱스 검증 |

### ④ 5단계: k6 부하 테스트 (결제 트랜잭션 분리 전·후 비교)

- **목적**: 외부 PG 승인 API 응답 지연(약 1초) 구간이 DB 트랜잭션에 포함될 때 발생하는 HikariCP 커넥션 고갈 병목을 재현하고, 트랜잭션 분리 효과를 정량적으로 검증.
- **테스트 조건**: `loadtest` 프로필(Mock Toss API `/mock-toss/confirm`), MySQL 8.0.42, Redis(Redisson 4.8.0), HikariCP `maximumPoolSize=10` / `connectionTimeout=3000ms`, k6 `shared-iterations` (`vus=50`, `iterations=200`, `maxDuration=60s`, request `timeout=10s`), `memberId=3` 소유 `LOAD_ORDER_1~200` (`id 475~674`, `PENDING`, `50,000원`).
- **원인**: `PaymentCommandService.confirmPayment()` 상단에 `@Transactional`이 붙어 있어, 내부 `TransactionTemplate`이 바깥 트랜잭션에 합류하면서 외부 Toss HTTP 호출 중에도 DB 커넥션을 점유 → `HikariPool-1` 고갈(`total=10, active=10, idle=0, waiting=4`, `3005~3006ms` timeout)로 `CannotCreateTransactionException` (`500 C002`) 발생.
- **조치**: 상단 `@Transactional` 제거 → 외부 PG 승인 API 호출을 트랜잭션 밖으로 분리하고, 예매 확정(`CONFIRMED`)·영수증(`Payment`) 저장·장바구니 삭제 구간만 `TransactionTemplate`으로 짧게 처리 (Redis `SETNX` + Lua Script 락, `existsByPaymentKey()`, 보상 취소는 그대로 유지).

| 지표 | Before (`@Transactional` 적용) | After (`@Transactional` 제거) | 개선 폭 |
| :--- | :---: | :---: | :---: |
| **성공률 (`status 200`)** | 60.00% (120 / 200) | **100.00% (200 / 200)** | **+40.00%p** |
| **실패율 (`http_req_failed`)** | 40.00% (80 / 200) | **0.00% (0 / 200)** | **-40.00%p (완전 해소)** |
| **총 소요 시간** | 13.1s | **6.6s** | **-49.6% (1.98배 단축)** |
| **전체 요청 처리량 (`http_reqs`)** | 15.32 req/s | **30.42 req/s** | **+98.5% (1.99배)** |
| **성공 처리량 (Goodput)** | 9.19 req/s | **30.42 req/s** | **+230.9% (3.31배)** |
| **응답 시간 `avg` / `med`** | 3.00s / 3.12s | **1.58s / 1.20s** | **-47.3% / -61.5%** |
| **응답 시간 `min` / `max`** | 1.02s / 3.60s | **1.02s / 2.99s** | 0.0% / **-16.9%** |
| **응답 시간 `p(90)` / `p(95)`** | 3.45s / 3.55s | **2.91s / 2.93s** | **-15.7% / -17.5%** |

> **측정 결과 해석**: `min=1.02s`는 외부 Mock API 자체의 지연 하한선이므로, 이번 개선은 외부 호출 속도가 아닌 **DB 커넥션 대기(큐잉 지연) 및 타임아웃 실패 제거**로 얻은 수치입니다. (`after.json` export 보관)

### ⑤ 확인한 한계 및 추후 개선 과제
- **검색 쿼리 B-Tree 인덱스 무력화 구간 (4단계 확인)**:
  - 검색 페이지 전체 목록(`getAllDataListBySearchPage`, 30건): **`82.5ms`** (`cost=5,091`) — `ORDER BY CASE WHEN ...` 표현식 정렬 → 진행 중/마감 분리 조회로 개선 검토
  - 제목 검색(`getDataListBySearchThings`, 0건): **`31.4ms`** (`cost=5,091`) — `LOWER(REPLACE(title, ' ', '')) LIKE '%...%'` 컬럼 가공 + 선행 `%` → `ngram FULLTEXT` 또는 정규화 컬럼 도입 검토
- **부하 테스트 꼬리 지연 및 환경 분리 (5단계 확인)**:
  - 동일 서버 내 `/mock-toss/confirm` 자기 호출(self-call) 경합 및 `spring.jpa.open-in-view`(OSIV) 설정 영향으로 `p(90)=2.91s` / 총 `6.6s` 구간이 남아 있음 → WireMock 등 외부 Mock 프로세스 분리, OSIV `false` 비교 실험, 다회(3회) 중앙값 측정 검토
- **결제 보상 실패 대응 고도화**:
  - `cancelTossPayment()` 호출 자체의 실패 또는 프로세스 장애(Dual-Write) 대비 `PAYMENT_CANCEL_FAILED` 상태 영속화 + 재시도 스케줄러/Outbox·PG 대사(Reconciliation) 배치 설계 검토

---

## 6. 로컬 실행 환경 설정

민감 정보(DB, JWT, OAuth, Toss, KOPIS, Gemini 키)는 저장소에 포함하지 않고 환경변수 또는 별도 로컬 설정 파일로 주입합니다.

- **Redis 실행**: `docker run -d --name kpass-redis -p 6379:6379 redis:7`
- **필수 환경변수**: `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD`, `JWT_SECRET`, `KOPIS_API_KEY`, `TOSS_SECRET_KEY`, `GEMINI_API_KEY` *(및 OAuth client-id/secret)*
- **프론트엔드(로컬)**: 루트에 `.env.development` 생성 후 `VITE_API_BASE_URL=http://localhost:8080` 설정 *(운영 빌드 시 빈 값으로 Nginx 프록시 연동)*
- **빌드**: `./gradlew bootJar` (`jar` 태스크 비활성화로 실행 JAR만 생성)
