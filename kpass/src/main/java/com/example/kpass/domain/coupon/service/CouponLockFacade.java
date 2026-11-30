package com.example.kpass.domain.coupon.service;

import java.util.concurrent.TimeUnit;

import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;

import com.example.kpass.domain.coupon.dto.CouponIssueResponse;

import lombok.RequiredArgsConstructor;

/**
 * [면접 핵심 포인트: 왜 CouponService와 CouponLockFacade를 분리했나요?]
 * 스프링의 @Transactional은 메서드가 완전히 끝난 뒤에 DB에 커밋(반영)됩니다.
 * 만약 한 메서드 안에 락 획득/해제와 @Transactional을 같이 쓰면, DB에 아직 반영되기 전에 락이 먼저 풀려서
 * 다음 사람이 이전 잔여 수량을 읽는(동시성 깨짐) 문제가 생깁니다.
 * 그래서 바깥 클래스(Facade)에서 먼저 Redisson 락을 잡고 -> 안쪽(CouponService) 트랜잭션이 커밋까지 끝난 뒤 -> 락을 해제하도록 분리했습니다.
 */

@Component
@RequiredArgsConstructor
public class CouponLockFacade {
	
	private final RedissonClient redissonClient;
	private final CouponService couponService;
	
	private static final String LOCK_PREFIX = "lock:counpon:";
	
	
	public CouponIssueResponse issueCouponWithLock(Long memberId, String code) {
		if (code == null || code.isBlank()) {
			throw new IllegalArgumentException("쿠폰 코드가 올바르지 않습니다.");
		}
		
		
		// 쿠폰 코드 별로 고유한 Redis 락 객체 생성
		RLock lock = redissonClient.getLock(LOCK_PREFIX + code);
		boolean isLocked = false;
		
		try {
			// tryLock 대기 3초, 점유5초, 시간 단위) -> 다른 사람 쓰면 3초 대기. 서버 죽어도 5초 지나면 락 풀림
			isLocked = lock.tryLock(3, 5, TimeUnit.SECONDS);
			if (!isLocked) {
				throw new IllegalStateException("요청이 몰려 처리가 지연되고 있습니다. 다시 시도해주세요");
			}
			
			// 락 잡은 상태에서 DB 트랜잭션 실행 및 커밋 완료
			return couponService.issueCoupon(memberId, code);
			
		} catch (InterruptedException e) {
			// 대기 중 스레드가 강제 종료될 경우 인터럽트 상태 복구
			Thread.currentThread().interrupt();
			throw new IllegalStateException("쿠폰 발급 중 오류가 발생했습니다.");
		} catch (DataIntegrityViolationException e) {
			// 2중 방어: DB에 INSERT가 들어가더라도 테이블의 UNIQUE 제약조건(ukMemberCoupon)이 방어
			throw new IllegalStateException("이미 처리되었습니다.");
		} finally {
			// 현재 스레드 락 획득, 락 쥐고 있을 시 반납(남의 락 해제 방지)
			if(isLocked && lock.isHeldByCurrentThread()) {
				lock.unlock();
			}
		}
		
	}
	
	
	
}
