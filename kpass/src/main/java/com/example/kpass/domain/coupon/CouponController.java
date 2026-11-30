package com.example.kpass.domain.coupon;

import java.util.List;
import java.util.Map;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.example.kpass.domain.coupon.dto.CouponEventResponse;
import com.example.kpass.domain.coupon.dto.CouponIssueRequest;
import com.example.kpass.domain.coupon.dto.CouponIssueResponse;
import com.example.kpass.domain.coupon.dto.MyCouponResponse;
import com.example.kpass.domain.coupon.service.CouponLockFacade;
import com.example.kpass.domain.coupon.service.CouponService;
import com.example.kpass.global.auth.LoginMember;

import lombok.RequiredArgsConstructor;

@RestController
@RequestMapping("/api/v1/coupons")
@RequiredArgsConstructor

public class CouponController {
	
	private final CouponService couponService;
	private final CouponLockFacade couponLockFacade;
	
	// 내 보유 쿠폰 목록 조회(결제창)
	@PostMapping("/my")
	public ResponseEntity<List<MyCouponResponse>> getMyCoupons( 
			@LoginMember Long memberId) {
		
		List<MyCouponResponse> result = couponService.getMyUsableCoupons(memberId);
		return ResponseEntity.ok(result);
	}
	
	// 진행 중인 선착순 쿠폰 목록 조회(상단 헤더)
	@PostMapping("/events")
	public ResponseEntity<List<CouponEventResponse>> getCouponEvents(
			@LoginMember Long memberId) {
		
		List<CouponEventResponse> result = couponService.getActiveCouponEvents(memberId);
		return ResponseEntity.ok(result);
	}
	
	// 선착순 쿠폰 발급 요청(Redisson 분산 락 적용)
	@PostMapping("/issue")
	public ResponseEntity<?> issueCoupon(
			@LoginMember Long memberId,
			@RequestBody CouponIssueRequest request) {
		
		try {
			CouponIssueResponse response = couponLockFacade.issueCouponWithLock(memberId, request.getCode());
			return ResponseEntity.ok(response);
		} catch (IllegalStateException | IllegalArgumentException e) {
			// 중복발급이나 수량 소진 시 400에러와 함께 JSON -> alert
			return ResponseEntity.badRequest().body(Map.of("message", e.getMessage()));
		}
		
	}
	
	
	
}
