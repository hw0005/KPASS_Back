package com.example.kpass.global.auth;

import java.io.IOException;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import com.example.kpass.global.error.BusinessException;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;

@Component
@RequiredArgsConstructor
//OncePerRequestFilter: 한 번의 API 요청당 이 필터가 딱 1번만 실행되도록 보장하는 스프링 클래스
public class JwtAuthenticationFilter extends OncePerRequestFilter {

	private static final String BEARER_PREFIX = "Bearer ";
    private static final String BLACKLIST_PREFIX = "BL:";
	// 컨트롤러 가기 전 최전방 문지기
	// 언제 실행되나? 프론트엔드에서 백엔드로 들어오는 모든 HTTP 요청마다 컨트롤러에 도착하기 직전에 자동으로 먼저 실행됩니다.
	private final JwtProvider jwtProvider;
    private final StringRedisTemplate redisTemplate;
    
    @Override
	protected boolean shouldNotFilter(HttpServletRequest request) {
		String path = request.getRequestURI();
		// k6부하테스트
//		return path.startsWith("/mock-toss/") || (path.startsWith("/api/v1/auth/") && !path.equals("/api/v1/auth/logout"));
		return path.startsWith("/api/v1/auth/") && !path.equals("/api/v1/auth/logout");
	}
    
    
	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
			throws ServletException, IOException {

		// 1. 프론트엔드가 보낸 HTTP 요청 헤더에서 "Authorization" 값을 꺼냄
		String authHeader = request.getHeader("Authorization");

		// 2. 헤더에 토큰이 실려온 경우에만 검사 진행
		// (토큰이 없는 비로그인 요청은 그냥 통과시킴 -> 로그인 API나 공연 목록 조회 같은 공개 API를 위해)
		if (authHeader != null && !authHeader.isBlank()) {

			// "Bearer eyJhbG..." 형태에서 앞의 "Bearer " 7글자를 떼어내고 순수 토큰 문자열만 추출
			String token = authHeader.startsWith(BEARER_PREFIX)
                    ? authHeader.substring(BEARER_PREFIX.length()).trim()
                    : authHeader.trim();

			if (!token.isEmpty()) {
                try {
                    // 1. 서명·만료 검증을 먼저 수행해 위조/만료 토큰의 불필요한 Redis 조회를 차단
                    Long memberId = jwtProvider.getMemberId(token);

                    // 2. 정상 서명 토큰에 대해서만 Redis 로그아웃 블랙리스트 확인
                    Boolean isBlacklisted = redisTemplate.hasKey(BLACKLIST_PREFIX + token);
                    if (Boolean.TRUE.equals(isBlacklisted)) {
                        response.sendError(HttpServletResponse.SC_UNAUTHORIZED, "로그아웃된 토큰입니다.");
                        return;
                    }

                    request.setAttribute("loginMemberId", memberId);
                } catch (BusinessException e) {
                    response.sendError(HttpServletResponse.SC_UNAUTHORIZED, "유효하지 않은 토큰입니다.");
                    return;
                }
            }
		}

		// 6. 다음 단계(스프링 시큐리티 -> 컨트롤러)로 요청을 계속 흘려보냄 (이 줄이 없으면 요청이 멈춤)
		filterChain.doFilter(request, response);
	}

}
