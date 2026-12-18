package com.example.kpass.domain.payment.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestClient;

import com.example.kpass.domain.member.entity.Member;
import com.example.kpass.domain.member.repository.MemberRepository;
import com.example.kpass.domain.payment.repository.PaymentRepository;
import com.example.kpass.domain.reservation.dto.ReservationDtos.ConfirmPaymentRequest;
import com.example.kpass.domain.reservation.entity.Reservation;
import com.example.kpass.domain.reservation.entity.ReservationStatus;
import com.example.kpass.domain.reservation.repository.ReservationRepository;

/**
 * [3단계 동시성 통합 테스트] PaymentCommandService (동일 orderId 10회 동시 결제 승인 — 따닥 방지)
 *
 * - 목적: 실제 MySQL + Redis 환경에서 외부 tossRestClient만 Mock(300ms 지연)으로 교체해 동일 주문으로
 * 10건이 동시에 들어와도 1) 토스 승인 API는 1회만 호출되고(9건 Redis SETNX 차단) 2) DB Payment 영수증은
 * 1건만 저장되며 3) 종료 후 Redis 락 키가 Lua 스크립트로 해제되는지 검증한다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class PaymentIdempotencyTest {

	@Autowired
	private PaymentCommandService paymentCommandService;

	@Autowired
	private MemberRepository memberRepository;

	@Autowired
	private ReservationRepository reservationRepository;

	@Autowired
	private PaymentRepository paymentRepository;

	@Autowired
	private StringRedisTemplate stringRedisTemplate;

	@Autowired
	private JdbcTemplate jdbcTemplate;

	// 외부 토스 PG 호출만 Mock으로 교체 (실제 Redis·MySQL·TransactionTemplate은 그대로 사용)
	@MockitoBean
	private RestClient tossRestClient;

	private Long createdMemberId;
	private Long createdReservationId;
	private String createdOrderUid;
	private String testPaymentKey;

	@AfterEach
	void tearDown() {
		// FK 제약 순서: Payment -> Reservation -> Member -> Redis 락 키 정리
		try {
			if (testPaymentKey != null) {
				jdbcTemplate.update("DELETE FROM payment WHERE paymentKey = ?", testPaymentKey);
			}
			if (createdReservationId != null) {
				reservationRepository.deleteById(createdReservationId);
			}
			if (createdMemberId != null) {
				memberRepository.deleteById(createdMemberId);
			}
		} finally {
			if (createdOrderUid != null) {
				stringRedisTemplate.delete("pay:lock:" + createdOrderUid);
			}
			testPaymentKey = null;
			createdReservationId = null;
			createdMemberId = null;
			createdOrderUid = null;
		}
	}

	private Member saveTestMember() {
		Member member = Member.builder().email("idempotency_" + UUID.randomUUID() + "@test.com").nickname("결제테스터")
				.provider("LOCAL").role("USER").build();
		Member saved = memberRepository.saveAndFlush(member);
		createdMemberId = saved.getId();
		return saved;
	}

	/**
	 * [테스트 1] 동일 orderId 10회 동시 승인 요청 (따닥 방어) - 300ms 지연 이유: 응답이 0ms면 1번째 요청이 너무 빨리
	 * 끝나 락이 풀린 뒤 다음 요청이 들어오므로, 실제 PG 왕복 지연을 모사해 10개 스레드가 확실히 락 경합을 일으키게 한다.
	 */
	@Test
	@DisplayName("동일 orderId로 동시 10회 결제 승인 요청 시 1회만 승인·호출되고 9회는 차단된다")
	void confirmPayment_sameOrderId_10ConcurrentRequests_onlyOneApproved() throws InterruptedException {
		// Given
		Member member = saveTestMember();
		Reservation reservation = Reservation.builder().member(member).orderName("멱등성 테스트 공연").ticketQuantity(1)
				.totalPrice(50000).expiredAt(LocalDateTime.now().plusMinutes(5)).build();
		Reservation savedRes = reservationRepository.saveAndFlush(reservation);
		createdReservationId = savedRes.getId();
		createdOrderUid = savedRes.getOrderUid();
		testPaymentKey = "toss_test_" + UUID.randomUUID().toString().replace("-", "");

		long beforePaymentCount = paymentRepository.count();

		// 토스 /confirm Mock 설정 (워커 스레드 시작 전 메인 스레드에서 완료)
		AtomicInteger tossCallCount = new AtomicInteger();
		RestClient.RequestBodyUriSpec uriSpec = mock(RestClient.RequestBodyUriSpec.class);
		RestClient.RequestBodySpec bodySpec = mock(RestClient.RequestBodySpec.class);
		RestClient.ResponseSpec responseSpec = mock(RestClient.ResponseSpec.class);

		when(tossRestClient.post()).thenReturn(uriSpec);
		when(uriSpec.uri("/confirm")).thenReturn(bodySpec);
		when(bodySpec.body(anyMap())).thenReturn(bodySpec);
		when(bodySpec.retrieve()).thenReturn(responseSpec);
		when(responseSpec.body(Map.class)).thenAnswer(invocation -> {
			tossCallCount.incrementAndGet();
			Thread.sleep(300);
			return Map.of("method", "카드");
		});

		final int requestCount = 10;
		ExecutorService executor = Executors.newFixedThreadPool(requestCount);
		CountDownLatch readyLatch = new CountDownLatch(requestCount);
		CountDownLatch startLatch = new CountDownLatch(1);
		CountDownLatch doneLatch = new CountDownLatch(requestCount);

		AtomicInteger successCount = new AtomicInteger();
		AtomicInteger blockedCount = new AtomicInteger();
		AtomicInteger otherFailCount = new AtomicInteger();
		Queue<String> unexpectedErrors = new ConcurrentLinkedQueue<>();

		// When
		boolean finished;
		long elapsedMs;
		try {
			for (int i = 0; i < requestCount; i++) {
				executor.submit(() -> {
					ConfirmPaymentRequest req = new ConfirmPaymentRequest();
					ReflectionTestUtils.setField(req, "paymentKey", testPaymentKey);
					ReflectionTestUtils.setField(req, "orderId", createdOrderUid);
					ReflectionTestUtils.setField(req, "amount", 50000);

					readyLatch.countDown();
					try {
						startLatch.await();
						paymentCommandService.confirmPayment(member.getId(), req);
						successCount.incrementAndGet();
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
						otherFailCount.incrementAndGet();
						if (unexpectedErrors.size() < 5) {
							unexpectedErrors.add(e.getClass().getSimpleName() + ": " + e.getMessage());
						}
					} catch (IllegalStateException e) {
						blockedCount.incrementAndGet(); // "이미 결제 승인이 진행 중이거나..." 차단
					} catch (Exception e) {
						otherFailCount.incrementAndGet();
						if (unexpectedErrors.size() < 5) {
							unexpectedErrors.add(e.getClass().getSimpleName() + ": " + e.getMessage());
						}
					} finally {
						doneLatch.countDown();
					}
				});
			}

			readyLatch.await();
			long startNs = System.nanoTime();
			startLatch.countDown();
			finished = doneLatch.await(30, TimeUnit.SECONDS);
			elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
			if (!finished) {
				executor.shutdownNow();
			}
		} finally {
			executor.shutdown();
		}

		// Then
		assertTrue(finished, "30초 내에 모든 결제 요청이 종료되어야 함");

		long savedPaymentDelta = paymentRepository.count() - beforePaymentCount;
		Reservation afterRes = reservationRepository.findById(createdReservationId).orElseThrow();
		Boolean lockStillExists = stringRedisTemplate.hasKey("pay:lock:" + createdOrderUid);

		System.out.println("===== [결제 멱등성 동일 orderId 10회 결과] =====");
		System.out.printf("소요시간=%dms | 성공=%d건 | 차단=%d건 | 기타예외=%d건 | 토스 API 호출=%d회 | DB 영수증 증가=%d건 | 예매상태=%s | 락잔존=%s%n",
				elapsedMs, successCount.get(), blockedCount.get(), otherFailCount.get(), tossCallCount.get(),
				savedPaymentDelta, afterRes.getStatus(), lockStillExists);
		if (!unexpectedErrors.isEmpty()) {
			System.out.println("기타예외 샘플: " + unexpectedErrors);
		}

		assertEquals(requestCount, successCount.get() + blockedCount.get() + otherFailCount.get(),
				"전체 요청 수 합계가 일치해야 함");
		assertEquals(0, otherFailCount.get(), "예상치 못한 예외가 발생하지 않아야 함");
		assertEquals(1, successCount.get(), "정확히 1건만 결제 성공해야 함");
		assertEquals(9, blockedCount.get(), "나머지 9건은 차단되어야 함");
		assertEquals(1, tossCallCount.get(), "토스 승인 API는 1회만 호출되어야 함");
		assertEquals(1, savedPaymentDelta, "DB Payment 영수증은 1건만 저장되어야 함");
		assertEquals(ReservationStatus.CONFIRMED, afterRes.getStatus(), "예매 상태는 CONFIRMED여야 함");
		assertFalse(Boolean.TRUE.equals(lockStillExists), "정상 완료 후 Redis 락 키는 해제되어 있어야 함");
	}
}