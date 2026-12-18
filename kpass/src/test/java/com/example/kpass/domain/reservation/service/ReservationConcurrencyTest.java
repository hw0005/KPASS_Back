package com.example.kpass.domain.reservation.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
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

import com.example.kpass.domain.member.entity.Member;
import com.example.kpass.domain.member.repository.MemberRepository;
import com.example.kpass.domain.performance.entity.Performance;
import com.example.kpass.domain.performance.entity.PerformanceSeatPrice;
import com.example.kpass.domain.performance.repository.PerformanceRepository;
import com.example.kpass.domain.performance.repository.PerformanceSeatPriceRepository;
import com.example.kpass.domain.reservation.dto.ReservationDtos.CreateReservationRequest;
import com.example.kpass.domain.reservation.dto.ReservationDtos.CreateReservationResponse;
import com.example.kpass.domain.reservation.dto.ReservationDtos.ReservationItemRequest;
import com.example.kpass.domain.reservation.repository.ReservationRepository;

/**
 * [3단계 동시성 통합 테스트] ReservationCommandService (실제 MySQL + Redis Redisson
 * MultiLock)
 *
 * - 주의: 테스트 메서드에 @Transactional을 붙이지 않는다. (셋업 데이터가 커밋되지 않으면 워커 스레드의 별도 DB 커넥션에서
 * 조회되지 않음) - 측정 지표: 초과 차감 0건, 교차 예매 데드락/락 실패 건수
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ReservationConcurrencyTest {

	@Autowired
	private ReservationCommandService reservationCommandService;

	@Autowired
	private MemberRepository memberRepository;

	@Autowired
	private PerformanceRepository performanceRepository;

	@Autowired
	private PerformanceSeatPriceRepository performanceSeatPriceRepository;

	@Autowired
	private ReservationRepository reservationRepository;

	// 기존 데이터를 건드리지 않도록 이번 테스트가 생성한 ID만 추적해 삭제
	private final Queue<Long> createdReservationIds = new ConcurrentLinkedQueue<>();
	private final List<Long> createdSeatPriceIds = new ArrayList<>();
	private final List<Long> createdMemberIds = new ArrayList<>();
	private Long createdPerformanceId;

	@AfterEach
	void tearDown() {
		// FK 제약 순서: Reservation(cascade로 ReservationItem 삭제) -> SeatPrice ->
		// Performance -> Member
		try {
			if (!createdReservationIds.isEmpty()) {
				reservationRepository.deleteAllById(createdReservationIds);
			}
			if (!createdSeatPriceIds.isEmpty()) {
				performanceSeatPriceRepository.deleteAllById(createdSeatPriceIds);
			}
			if (createdPerformanceId != null) {
				performanceRepository.deleteById(createdPerformanceId);
			}
			if (!createdMemberIds.isEmpty()) {
				memberRepository.deleteAllById(createdMemberIds);
			}
		} finally {
			createdReservationIds.clear();
			createdSeatPriceIds.clear();
			createdPerformanceId = null;
			createdMemberIds.clear();
		}
	}

	private Member saveTestMember(int idx) {
		Member member = Member.builder().email("concurrency_" + idx + "_" + UUID.randomUUID() + "@test.com")
				.nickname("테스터" + idx).provider("LOCAL").role("USER").build();
		Member saved = memberRepository.saveAndFlush(member);
		createdMemberIds.add(saved.getId());
		return saved;
	}

	private Performance saveTestPerformance() {
		Performance performance = Performance.builder().externalId("TEST_" + UUID.randomUUID()).title("동시성 테스트 공연")
				.category("뮤지컬").region("서울").venue("테스트 공연장").price(10000).stockQuantity(100)
				.startDate(LocalDate.now()).endDate(LocalDate.now().plusDays(30)).build();
		Performance saved = performanceRepository.saveAndFlush(performance);
		createdPerformanceId = saved.getId();
		return saved;
	}

	private PerformanceSeatPrice saveTestSeatPrice(Performance performance, String seatType, int price, int stock) {
		PerformanceSeatPrice seatPrice = PerformanceSeatPrice.builder().seatType(seatType).price(price).stock(stock)
				.build();
		seatPrice.setPerformance(performance); // 빌더 생성자에 performance가 없어 setter로 연결
		PerformanceSeatPrice saved = performanceSeatPriceRepository.saveAndFlush(seatPrice);
		createdSeatPriceIds.add(saved.getId());
		return saved;
	}

	private int getRemainingStock(Long seatPriceId) {
		PerformanceSeatPrice seat = performanceSeatPriceRepository.findById(seatPriceId).orElseThrow();
		return seat.getStock();
	}

	private CreateReservationRequest createRequest(Long perfId, List<Long> seatPriceIds, int unitPrice) {
		List<ReservationItemRequest> items = new ArrayList<>();
		for (Long seatPriceId : seatPriceIds) {
			ReservationItemRequest item = new ReservationItemRequest();
			item.setPerformanceId(perfId);
			item.setSeatPriceId(seatPriceId);
			item.setQuantity(1);
			items.add(item);
		}
		CreateReservationRequest req = new CreateReservationRequest();
		req.setItems(items);
		req.setTotalPrice(unitPrice * seatPriceIds.size());
		return req;
	}

	// 원인 체인까지 훑어 DB 데드락 / 락 획득 예외 여부 판별
	private boolean isDeadlockException(Throwable t) {
		Throwable cur = t;
		while (cur != null) {
			String msg = (cur.getMessage() != null) ? cur.getMessage().toLowerCase() : "";
			String cls = cur.getClass().getSimpleName().toLowerCase();
			if (msg.contains("deadlock") || cls.contains("cannotacquirelock") || cls.contains("pessimisticlocking")) {
				return true;
			}
			cur = cur.getCause();
		}
		return false;
	}

	private void recordUnexpectedError(Queue<String> samples, Throwable t) {
		if (samples.size() < 5) {
			samples.add(t.getClass().getSimpleName() + ": " + t.getMessage());
		}
	}

	/**
	 * [테스트 1] 재고 동시성 경합 (50석 / 100명 동시 예매) - TransactionTemplate(커밋 완료 후 락 해제) +
	 * Redisson 락 조합으로 초과 차감(Lost Update)이 0건임을 실제 DB·Redis로 검증한다.
	 */
	@Test
	@DisplayName("재고 동시성: 50석에 100명이 동시에 예매해도 초과 차감은 0건이고 재고 합계가 일치한다")
	void concurrentReservation_50Seats_100Users_noOversell() throws InterruptedException {
		// Given
		final int initialStock = 50;
		final int userCount = 100;
		final int unitPrice = 10000;

		Performance performance = saveTestPerformance();
		PerformanceSeatPrice seat = saveTestSeatPrice(performance, "VIP", unitPrice, initialStock);

		List<Long> memberIds = new ArrayList<>();
		for (int i = 0; i < userCount; i++) {
			memberIds.add(saveTestMember(i).getId());
		}

		ExecutorService executor = Executors.newFixedThreadPool(userCount);
		CountDownLatch readyLatch = new CountDownLatch(userCount);
		CountDownLatch startLatch = new CountDownLatch(1);
		CountDownLatch doneLatch = new CountDownLatch(userCount);

		AtomicInteger successCount = new AtomicInteger();
		AtomicInteger soldOutCount = new AtomicInteger();
		AtomicInteger lockTimeoutCount = new AtomicInteger();
		AtomicInteger otherFailCount = new AtomicInteger();
		Queue<String> unexpectedErrors = new ConcurrentLinkedQueue<>();

		// When
		boolean finished;
		long elapsedMs;
		try {
			for (int i = 0; i < userCount; i++) {
				final Long memberId = memberIds.get(i);
				executor.submit(() -> {
					readyLatch.countDown();
					try {
						startLatch.await();
						CreateReservationRequest req = createRequest(performance.getId(), List.of(seat.getId()),
								unitPrice);
						CreateReservationResponse res = reservationCommandService.createHoldResponse(memberId, req);
						createdReservationIds.add(res.getReservationId());
						successCount.incrementAndGet();
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
						otherFailCount.incrementAndGet();
						recordUnexpectedError(unexpectedErrors, e);
					} catch (Exception e) {
						String msg = (e.getMessage() != null) ? e.getMessage() : "";
						if (msg.contains("몰려 지연")) {
							lockTimeoutCount.incrementAndGet(); // Redisson tryLock 대기 초과
						} else if (msg.contains("재고") || msg.contains("매진") || msg.contains("부족")) {
							soldOutCount.incrementAndGet(); // 정상 품절 거절
						} else {
							otherFailCount.incrementAndGet();
							recordUnexpectedError(unexpectedErrors, e);
						}
					} finally {
						doneLatch.countDown();
					}
				});
			}

			readyLatch.await();
			long startNs = System.nanoTime(); // 순수 동시 경합 구간만 측정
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
		assertTrue(finished, "30초 내에 모든 예매 요청이 종료되어야 함");

		int remainingStock = getRemainingStock(seat.getId());
		int oversellCount = Math.max(0, successCount.get() - initialStock);

		System.out.println("===== [재고 동시성 50석 / 100명 결과] =====");
		System.out.printf("소요시간=%dms | 성공=%d건 | 품절거절=%d건 | 락타임아웃=%d건 | 기타예외=%d건%n", elapsedMs, successCount.get(),
				soldOutCount.get(), lockTimeoutCount.get(), otherFailCount.get());
		System.out.printf("초기재고=%d | DB잔여재고=%d | 초과차감=%d건%n", initialStock, remainingStock, oversellCount);
		if (!unexpectedErrors.isEmpty()) {
			System.out.println("기타예외 샘플: " + unexpectedErrors);
		}

		assertEquals(userCount, successCount.get() + soldOutCount.get() + lockTimeoutCount.get() + otherFailCount.get(),
				"전체 요청 수 합계가 일치해야 함");
		assertEquals(0, otherFailCount.get(), "예상치 못한 예외가 발생하지 않아야 함");
		assertTrue(remainingStock >= 0, "잔여 재고는 음수가 될 수 없음");
		assertEquals(0, oversellCount, "초과 차감은 0건이어야 함");
		assertEquals(initialStock - successCount.get(), remainingStock, "초기재고 - 성공건수 == DB잔여재고");
		assertEquals(successCount.get(), createdReservationIds.size(), "생성된 예매 건수가 성공 건수와 일치해야 함");

		if (lockTimeoutCount.get() == 0) {
			assertEquals(initialStock, successCount.get());
			assertEquals(0, remainingStock);
		}
	}

	/**
	 * [테스트 2] 좌석 교차 예매 스트레스 테스트 (50쌍 = 총 100건 동시 예매) - 절반은 (좌석1, 좌석2), 나머지 절반은
	 * (좌석2, 좌석1) 순서로 요청할 때 Collections.sort 오름차순 MultiLock 정렬로 데드락 없이 처리되는지 검증한다.
	 */
	@Test
	@DisplayName("교차 예매: (좌석1, 좌석2)와 (좌석2, 좌석1) 50쌍 동시 예매 시 데드락은 0건이다")
	void concurrentCrossReservation_50Pairs_noDeadlock() throws InterruptedException {
		// Given: 재고 부족을 변수에서 제외하기 위해 두 좌석 모두 200석으로 세팅
		final int pairCount = 50;
		final int totalUsers = pairCount * 2;
		final int initialStock = 200;
		final int unitPrice = 10000;

		Performance performance = saveTestPerformance();
		PerformanceSeatPrice seat1 = saveTestSeatPrice(performance, "A석", unitPrice, initialStock);
		PerformanceSeatPrice seat2 = saveTestSeatPrice(performance, "B석", unitPrice, initialStock);

		List<Long> memberIds = new ArrayList<>();
		for (int i = 0; i < totalUsers; i++) {
			memberIds.add(saveTestMember(1000 + i).getId());
		}

		ExecutorService executor = Executors.newFixedThreadPool(totalUsers);
		CountDownLatch readyLatch = new CountDownLatch(totalUsers);
		CountDownLatch startLatch = new CountDownLatch(1);
		CountDownLatch doneLatch = new CountDownLatch(totalUsers);

		AtomicInteger successCount = new AtomicInteger();
		AtomicInteger deadlockCount = new AtomicInteger();
		AtomicInteger lockTimeoutCount = new AtomicInteger();
		AtomicInteger otherFailCount = new AtomicInteger();
		Queue<String> unexpectedErrors = new ConcurrentLinkedQueue<>();

		// When
		boolean finished;
		long elapsedMs;
		try {
			for (int i = 0; i < totalUsers; i++) {
				final Long memberId = memberIds.get(i);
				final List<Long> requestedSeats = (i % 2 == 0) ? List.of(seat1.getId(), seat2.getId())
						: List.of(seat2.getId(), seat1.getId());

				executor.submit(() -> {
					readyLatch.countDown();
					try {
						startLatch.await();
						CreateReservationRequest req = createRequest(performance.getId(), requestedSeats, unitPrice);
						CreateReservationResponse res = reservationCommandService.createHoldResponse(memberId, req);
						createdReservationIds.add(res.getReservationId());
						successCount.incrementAndGet();
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
						otherFailCount.incrementAndGet();
						recordUnexpectedError(unexpectedErrors, e);
					} catch (Exception e) {
						if (isDeadlockException(e)) {
							deadlockCount.incrementAndGet();
						} else if (e.getMessage() != null && e.getMessage().contains("몰려 지연")) {
							lockTimeoutCount.incrementAndGet();
						} else {
							otherFailCount.incrementAndGet();
							recordUnexpectedError(unexpectedErrors, e);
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
		assertTrue(finished, "30초 내에 모든 교차 예매 요청이 종료되어야 함");

		int rem1 = getRemainingStock(seat1.getId());
		int rem2 = getRemainingStock(seat2.getId());

		System.out.println("===== [교차 예매 50쌍(100건) 결과] =====");
		System.out.printf("소요시간=%dms | 성공=%d/%d | 데드락=%d건 | 락타임아웃=%d건 | 기타예외=%d건%n", elapsedMs, successCount.get(),
				totalUsers, deadlockCount.get(), lockTimeoutCount.get(), otherFailCount.get());
		System.out.printf("좌석1 잔여=%d | 좌석2 잔여=%d%n", rem1, rem2);
		if (!unexpectedErrors.isEmpty()) {
			System.out.println("기타예외 샘플: " + unexpectedErrors);
		}

		assertEquals(totalUsers,
				successCount.get() + deadlockCount.get() + lockTimeoutCount.get() + otherFailCount.get(),
				"전체 요청 수 합계가 일치해야 함");
		assertEquals(0, deadlockCount.get(), "데드락 발생 건수는 0건이어야 함");
		assertEquals(0, otherFailCount.get(), "예상치 못한 예외가 발생하지 않아야 함");
		assertEquals(initialStock - successCount.get(), rem1, "좌석1 차감 정합성 일치");
		assertEquals(initialStock - successCount.get(), rem2, "좌석2 차감 정합성 일치");
	}
}