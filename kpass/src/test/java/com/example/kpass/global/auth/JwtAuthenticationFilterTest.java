package com.example.kpass.global.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import com.example.kpass.global.error.BusinessException;

import jakarta.servlet.FilterChain;

/**
 * [2단계 핵심 단위 테스트] JwtAuthenticationFilter (보안 필터 핵심 검증)
 * - 로그아웃 블랙리스트 차단과 위조 토큰 Redis 미조회 차단 2개만 검증한다.
 */
@ExtendWith(MockitoExtension.class)
class JwtAuthenticationFilterTest {

    @Mock
    private JwtProvider jwtProvider;

    @Mock
    private StringRedisTemplate redisTemplate;

    @Mock
    private FilterChain filterChain;

    @InjectMocks
    private JwtAuthenticationFilter filter;

    /**
     * [테스트 1] 로그아웃 블랙리스트 토큰 401 차단
     * - 무슨 테스트? /api/v1/auth/logout은 필터 대상이며, 이미 로그아웃(BL: 등록)된 토큰은 401로 막는지 검증.
     */
    @Test
    @DisplayName("로그아웃 경로는 필터 대상이며 블랙리스트 토큰이면 401을 반환한다")
    void logoutPath_blacklistedToken_returns401() throws Exception {
        // Given
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/auth/logout");
        request.addHeader("Authorization", "Bearer logged.out.token");
        MockHttpServletResponse response = new MockHttpServletResponse();

        when(jwtProvider.getMemberId("logged.out.token")).thenReturn(1L);
        when(redisTemplate.hasKey("BL:logged.out.token")).thenReturn(true);

        // When
        filter.doFilter(request, response, filterChain);

        // Then
        assertEquals(401, response.getStatus());
        verifyNoInteractions(filterChain);
    }

    /**
     * [테스트 2] 위조·만료 토큰 Redis 조회 차단
     * - 무슨 테스트? 서명이 깨진 토큰은 불필요한 Redis 조회 없이 곧바로 401을 반환하는지 검증.
     */
    @Test
    @DisplayName("위조·만료 토큰은 Redis 블랙리스트 조회 없이 401을 반환한다")
    void invalidToken_returns401WithoutRedisLookup() throws Exception {
        // Given
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/reservations");
        request.addHeader("Authorization", "Bearer bad.token");
        MockHttpServletResponse response = new MockHttpServletResponse();

        when(jwtProvider.getMemberId("bad.token")).thenThrow(mock(BusinessException.class));

        // When
        filter.doFilter(request, response, filterChain);

        // Then
        assertEquals(401, response.getStatus());
        verifyNoInteractions(redisTemplate, filterChain);
    }
}