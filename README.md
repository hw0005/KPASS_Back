# K-PASS — 공연 예매 · 결제 플랫폼 (Backend)

> 동시성 제어, 결제 멱등성·보상 트랜잭션, 다중 서버 인증 일관성, 외부 API 연동 안정성에 초점을 맞춰 설계·리팩토링한 Spring Boot 기반 공연 예매 백엔드 프로젝트입니다.

---

## 1. 기술 스택

| 영역 | 기술 / 버전 |
| :--- | :--- |
| **Language & Runtime** | Java 17, Gradle |
| **Framework** | Spring Boot 4.1.2 (Web, Data JPA, Security, Data Redis) |
| **ORM & Query** | Hibernate / Spring Data JPA, QueryDSL 5.0.0 (`jakarta`) |
| **Auth & Parsing** | JJWT 0.12.5, Jackson Dataformat XML (KOPIS API 파싱) |
| **Database & Cache** | MySQL (`mysql-connector-j`), Redis, Redisson 4.8.0 (`redisson-spring-boot-starter`) |
| **External API** | Toss Payments API, KOPIS 공연예술통합전산망 API, OAuth2 (Kakao / Naver / Google) |
| **Test** | JUnit 5, Mockito (`spring-boot-starter-test`) |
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
  - **트랜잭션 밖 외부 API 호출**: 토스 승인 API(`/confirm`)는 DB 트랜잭션 외부에서 호출하고, 확정·영수증 저장 시점에만 `TransactionTemplate`으로 재조회 후 Dirty Checking 수행.
  - **1차 방어선 (Redis 멱등성 락)**: `SETNX` + TTL 30초 + 요청별 `UUID` 소유권 식별 + **Lua Script(`GET` 비교 후 `DEL`)** 원자적 해제로 만료 후 타 요청의 락 오삭제 원천 차단.
  - **2차 방어선 (DB 중복 검증)**: `existsByPaymentKey()` 검증으로 기승인 결제 재처리 차단.
  - **보상 취소**: PG 승인 완료(`tossApproved = true`) 이후 DB 저장 예외 발생 시 토스 자동 취소 API(`/{paymentKey}/cancel`) 호출.

### ④ 외부 API(KOPIS) 대용량 수집 안정화 (`PerformanceBO`)
- **문제**: 수만 건 공연 XML 데이터 수집 중 순간 트래픽 폭증으로 WAF(`400 Request Blocked`) 차단 발생, 외부 API 호출과 DB 트랜잭션 결합 위험.
- **설계**:
  - `jackson-dataformat-xml` 기반 XML 파싱, 안전 대기(Throttling) 및 목록/상세 **2단계 자동 재시도(Retry)** 적용.
  - `existsByExternalId` 사전 조회 기반 **멱등성 Fast-Skip**으로 재실행 시 이미 적재된 데이터 스킵.
  - `@Transactional` Self-Invocation을 제거하고 `TransactionTemplate`으로 저장 시점만 트랜잭션 처리, `RestTemplate`에 **Connect 3초 / Read 5초 타임아웃** 부여.

### ⑤ 인증 · 회원 · QueryDSL · 예외 처리 구조 개선
- **QueryDSL 5.0 빌드 분리**: QClass 생성 경로를 `src/main/generated`로 고정하고 `clean` 태스크에서 자동 삭제되도록 구성, 조회 쿼리는 DTO Direct Projection + 조인 제거 `countQuery`로 분리.
- **OAuth2 확장성**: `OAuthService` 전략 패턴 + `OAuthUserInfoDto` 단일화로 Provider 추가 시 Controller 수정 최소화, `isRegistered` 기반 2단계 회원가입(계좌번호 등록) 구현.
- **SRP & 표준 예외**: `MemberValidator` 분리(이메일·닉네임 단건 `existsBy...` 검증으로 `NonUniqueResultException` 차단), `ErrorCode` + `BusinessException` + `GlobalExceptionHandler`로 JSON 에러 응답 규격 통일.

---

## 4. 트러블슈팅 요약

> 상세 원인 분석 및 해결 과정은 [docs/TROUBLESHOOTING.md](docs/TROUBLESHOOTING.md)에서 확인할 수 있습니다.

| 구분 | 핵심 문제 | 해결 조치 |
| :--- | :--- | :--- |
| **보안 / 인증** | `JwtAuthenticationFilter` 내 테스트용 백도어 잔존 | 백도어 제거, Redis 블랙리스트 기반 로그아웃 토큰 차단 정상화 |
| **Scale-Out** | 다중 인스턴스(`8080`/`8081`) 세션 불일치 | Stateless JWT + Redis(RT/블랙리스트) + `@LoginMember` 전환 |
| **결제 안정성** | 고정 락 값(`"PROCESSING"`), 짧은 TTL(10초), 무조건 `DEL` 오삭제 위험 | TTL 30초 + `UUID` 소유권 + Lua Script 원자적 해제 + `finally` 예외 격리 |
| **예매 동시성** | 취소 로직 락 누락, 고정 `leaseTime=3초`, `finally` 무방비 해제 | 생성·취소 동일 오름차순 `MultiLock`, Watchdog 활성화, `isLocked` 안전 해제 |
| **외부 API / 트랜잭션** | `PerformanceBO` 저장 누락, Self-Invocation, 타임아웃 부재 | `TransactionTemplate` 분리, `save()` 복구, Connect 3초 / Read 5초 설정 |
| **KOPIS WAF** | 대량 수집 중 WAF 차단 및 중단 | Throttling + 2단계 Retry + `existsByExternalId` Fast-Skip |
| **프론트 / 스키마** | Axios 헤더 누락, `memeberId` 오타 컬럼, 로컬/운영 `baseURL` 혼선 | 인터셉터 헤더 주입, 레거시 컬럼 `DROP`, `.env.development` 분리 |

---

## 5. 품질 검증 및 성능 개선 로드맵

| 단계 | 검증 항목 | 상태 | 산출물 / 목표 |
| :---: | :--- | :---: | :--- |
| **1단계** | 코드 검증 · 버그 수정 (보안, 락, 트랜잭션) | ✅ 완료 | 리팩토링 커밋 + `TROUBLESHOOTING.md` |
| **2단계** | JUnit5 단위 · 통합 테스트 | 🔄 진행 예정 | 결제 멱등성·보상 취소 / 예매 `MultiLock` 검증 |
| **3단계** | 동시성 테스트 (`CountDownLatch`) | ⏳ 예정 | 선착순·중복 결제·생성/취소 경합 정합성 비교 |
| **4단계** | MySQL `EXPLAIN ANALYZE` | ⏳ 예정 | 예매 내역 조회 쿼리 실행 계획 및 인덱스 튜닝 |
| **5단계** | k6 부하 테스트 | ⏳ 예정 | TPS · P95 지연시간 · 에러율 · 리소스 지표 |

---

## 6. 로컬 실행 환경 설정

민감 정보(DB, JWT, OAuth, Toss, KOPIS, Gemini 키)는 저장소에 포함하지 않고 환경변수 또는 별도 로컬 설정 파일로 주입합니다.

- **Redis 실행**: `docker run -d --name kpass-redis -p 6379:6379 redis:7`
- **필수 환경변수**: `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD`, `JWT_SECRET`, `KOPIS_API_KEY`, `TOSS_SECRET_KEY`, `GEMINI_API_KEY` *(및 OAuth client-id/secret)*
- **프론트엔드(로컬)**: 루트에 `.env.development` 생성 후 `VITE_API_BASE_URL=http://localhost:8080` 설정 *(운영 빌드 시 빈 값으로 Nginx 프록시 연동)*
- **빌드**: `./gradlew bootJar` (`jar` 태스크 비활성화로 실행 JAR만 생성)
