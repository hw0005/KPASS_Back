package com.example.kpass.domain.coupon.service;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import com.example.kpass.domain.coupon.entity.Coupon;
import com.example.kpass.domain.coupon.repository.CouponRepository;
import com.example.kpass.domain.coupon.repository.MemberCouponRepository;
import com.example.kpass.domain.member.entity.Member;
import com.example.kpass.domain.member.repository.MemberRepository;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
public class CouponCurrencyTest {

	@Autowired
	private CouponLockFacade couponLockFacade;

	@Autowired
	private CouponRepository couponRepository;

	@Autowired
	private MemberCouponRepository memberCouponRepository;

	@Autowired
	private MemberRepository memberRepository;

	@Autowired
	private JdbcTemplate jdbcTemplate;

	private static final String TEST_COUPON_CODE = "TEST_CONCURRENCY_10";
	private Long savedCouponId;
	private List<Long> testMemberIds = new ArrayList<>();

	@BeforeEach
	void setUp() {
		// 0. 이전 테스트에서 남아있을 수 있는 테스트 데이터 먼저 자동 정리
		cleanUpTestData();
		testMemberIds.clear();

		// 1. 10장짜리 테스트용 선착순 쿠폰 생성
		Coupon coupon = Coupon.builder()
				.code(TEST_COUPON_CODE)
				.name("동시성 테스트 10매 한정 쿠폰")
				.discountAmount(5000)
				.totalQuantity(10)
				.validUntil(LocalDateTime.now().plusDays(7))
				.build();
		Coupon savedCoupon = couponRepository.save(coupon);
		this.savedCouponId = savedCoupon.getId();

		// 2. 동시에 쿠폰 누를 가상의 회원 100명 생성
		for (int i = 1; i <= 100; i++) {
			Member member = Member.createLocal("concurrency_test_" + i + "@kpass.com", "1234", "동시성테스터" + i, null);
			Member savedMember = memberRepository.save(member);
			testMemberIds.add(savedMember.getId());
		}
	}

	@AfterEach
	void tearDown() {
		cleanUpTestData();
	}

	private void cleanUpTestData() {
		// 1. 테스트 회원들이 발급받은 쿠폰 내역 먼저 삭제
		jdbcTemplate.update(
				"DELETE FROM membercoupon WHERE memberId IN (SELECT id FROM member WHERE email LIKE '%currency_test_%')"
		);
		// 2. 테스트 쿠폰 코드로 발급된 내역이 있다면 삭제
		jdbcTemplate.update(
				"DELETE FROM membercoupon WHERE couponId IN (SELECT id FROM coupon WHERE code = ?)",
				TEST_COUPON_CODE
		);
		// 3. 테스트 쿠폰과 테스트 회원 삭제 (기존 샘플 1~3번은 유지)
		jdbcTemplate.update("DELETE FROM coupon WHERE code = ?", TEST_COUPON_CODE);
		jdbcTemplate.update("DELETE FROM member WHERE email LIKE '%currency_test_%'");
	}

	@Test
	@DisplayName("100명이 동시에 10장 쿠폰 요청 시 정확히 10명 성공, 90명 실패")
	void concurrentCouponIssueTest() throws InterruptedException {
		int threadCount = 100;

		// 동시에 32개 스레드가 요청 쏘기
		ExecutorService executorService = Executors.newFixedThreadPool(32);
		CountDownLatch latch = new CountDownLatch(threadCount);

		AtomicInteger successCount = new AtomicInteger(0);
		AtomicInteger failCount = new AtomicInteger(0);

		// 선점 순위 및 누가 가져갔는지 / 왜 실패했는지 기록용 (멀티스레드 안전 컬렉션)
		AtomicInteger winRank = new AtomicInteger(0);
		Queue<String> winnerLogs = new ConcurrentLinkedQueue<>();
		Map<String, AtomicInteger> failReasonMap = new ConcurrentHashMap<>();

		for (int i = 0; i < threadCount; i++) {
			final int testerNum = i + 1;
			final Long memberId = testMemberIds.get(i);

			executorService.submit(new Runnable() {
				@Override
				public void run() {
					try {
						couponLockFacade.issueCouponWithLock(memberId, TEST_COUPON_CODE);

						int rank = winRank.incrementAndGet();
						successCount.incrementAndGet();

						winnerLogs.add(String.format(
								"[%2d등 선점] 동시성테스터%-3d (memberId=%d) | 스레드: %-22s | 시각: %s",
								rank, testerNum, memberId, Thread.currentThread().getName(), LocalTime.now()
						));
					} catch (Exception e) {
						failCount.incrementAndGet();

						String reason = (e.getMessage() != null) ? e.getMessage() : e.getClass().getSimpleName();
						failReasonMap.putIfAbsent(reason, new AtomicInteger(0));
						failReasonMap.get(reason).incrementAndGet();
					} finally {
						latch.countDown();
					}
				}
			});
		}

		// 100명 스레드 모두 끝날때까지 대기
		latch.await();
		executorService.shutdown();

		// 결과 검증
		Coupon resultCoupon = couponRepository.findByCode(TEST_COUPON_CODE).orElseThrow();

		System.out.println("==========================================================================");
		System.out.println("총 요청 수 : " + threadCount);
		System.out.println("발급 성공 수 : " + successCount.get());
		System.out.println("발급 실패 수 : " + failCount.get());
		System.out.println("DB 남은 쿠폰 수량 : " + resultCoupon.getRemainQuantity());
		System.out.println("--------------------------------------------------------------------------");
		System.out.println("[선착순 당첨자 10명 명단 (Redis 락 선점 순서)]");
		for (String log : winnerLogs) {	
			System.out.println(log);
		}
		System.out.println("--------------------------------------------------------------------------");
		System.out.println("[탈락 사유 집계]");
		for (Map.Entry<String, AtomicInteger> entry : failReasonMap.entrySet()) {
			System.out.println("- " + entry.getKey() + " : " + entry.getValue().get() + "명");
		}
		System.out.println("==========================================================================");

		assertEquals(10, successCount.get());
		assertEquals(90, failCount.get());
		assertEquals(0, resultCoupon.getRemainQuantity());
	}
}