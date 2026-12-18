package com.example.kpass.domain.performance.service;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.net.URI;
import java.util.List;
import java.util.function.Consumer;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestTemplate;

import com.example.kpass.domain.performance.dto.kopis.KopisDetailResponseDto;
import com.example.kpass.domain.performance.dto.kopis.KopisListResponseDto;
import com.example.kpass.domain.performance.entity.Performance;
import com.example.kpass.domain.performance.repository.PerformanceRepository;

/**
 * [2단계 핵심 단위 테스트] PerformanceBO (KOPIS 외부 API 수집 파이프라인)
 * - 실제 KOPIS API·DB 없이 저장 경계, 파싱 실패 무재시도, Fast-Skip 3개만 검증한다.
 */
@ExtendWith(MockitoExtension.class)
class PerformanceBOTest {

    @Mock
    private VenueGeoService venueGeoService;

    @Mock
    private TransactionTemplate transactionTemplate;

    @Mock
    private PerformanceRepository performanceRepository;

    @Mock
    private RestTemplate restTemplate;

    private PerformanceBO performanceBO;

    @BeforeEach
    void setUp() {
        // 테스트 전용 4인자 패키지 프라이빗 생성자로 Mock RestTemplate 주입
        performanceBO = new PerformanceBO(
                venueGeoService, transactionTemplate, performanceRepository, restTemplate);
        ReflectionTestUtils.setField(performanceBO, "serviceKey", "TEST_SECRET_KEY");
    }

    // TransactionTemplate.executeWithoutResult(람다) 본문 실행 헬퍼
    private void stubTransactionExecution() {
        doAnswer(invocation -> {
            Consumer<TransactionStatus> action = invocation.getArgument(0);
            action.accept(mock(TransactionStatus.class));
            return null;
        }).when(transactionTemplate).executeWithoutResult(any());
    }

    /**
     * [테스트 1] 상세 수집 정상 저장 (save 누락 회귀 방지)
     * - 무슨 테스트? 상세 API 응답이 정상일 때 TransactionTemplate 안에서 save()가 1번 호출되는지 검증.
     */
    @Test
    @DisplayName("상세 조회 성공 시 TransactionTemplate 내부에서 공연을 저장한다")
    void fetchDetailAndSave_success() {
        // Given
        KopisDetailResponseDto detailDto = mock(KopisDetailResponseDto.class);
        KopisDetailResponseDto.KopisDetailItem detail = mock(KopisDetailResponseDto.KopisDetailItem.class);

        when(restTemplate.exchange(
                any(URI.class), eq(HttpMethod.GET), any(HttpEntity.class), eq(KopisDetailResponseDto.class)))
                .thenReturn(ResponseEntity.ok(detailDto));
        when(detailDto.getDetailList()).thenReturn(List.of(detail));
        when(detail.getPcseguidance()).thenReturn("R석 15,000원, S석 10,000원");
        when(detail.getPrfpdfrom()).thenReturn("2026.12.01");
        when(detail.getPrfpdto()).thenReturn("2026.12.31");
        when(detail.getPrfnm()).thenReturn("테스트 뮤지컬");
        when(detail.getGenrenm()).thenReturn("뮤지컬");
        when(detail.getArea()).thenReturn("서울특별시");
        when(detail.getFcltynm()).thenReturn("예술의전당");
        when(detail.getPoster()).thenReturn("http://example.com/poster.jpg");

        stubTransactionExecution();
        when(performanceRepository.existsByExternalId("KOPIS_PF001")).thenReturn(false);

        // When
        performanceBO.fetchDetailAndSave("PF001", "KOPIS_PF001");

        // Then
        verify(restTemplate, times(1)).exchange(
                any(URI.class), eq(HttpMethod.GET), any(HttpEntity.class), eq(KopisDetailResponseDto.class));
        verify(transactionTemplate, times(1)).executeWithoutResult(any());
        verify(performanceRepository, times(1)).existsByExternalId("KOPIS_PF001");
        verify(performanceRepository, times(1)).save(any(Performance.class));
    }

    /**
     * [테스트 2] 파싱 실패 시 재시도 차단
     * - 무슨 테스트? 날짜 형식이 깨진 응답이 와도 HTTP 에러로 오인해 API를 3번 재호출하지 않고 종료하는지 검증.
     */
    @Test
    @DisplayName("날짜 파싱 실패 시 API를 재시도하지 않고 트랜잭션 없이 종료한다")
    void fetchDetailAndSave_parseFailure_noRetry() {
        // Given
        KopisDetailResponseDto detailDto = mock(KopisDetailResponseDto.class);
        KopisDetailResponseDto.KopisDetailItem detail = mock(KopisDetailResponseDto.KopisDetailItem.class);

        when(restTemplate.exchange(
                any(URI.class), eq(HttpMethod.GET), any(HttpEntity.class), eq(KopisDetailResponseDto.class)))
                .thenReturn(ResponseEntity.ok(detailDto));
        when(detailDto.getDetailList()).thenReturn(List.of(detail));
        when(detail.getPcseguidance()).thenReturn("R석 15,000원");
        when(detail.getPrfpdfrom()).thenReturn("INVALID-DATE");

        // When
        performanceBO.fetchDetailAndSave("PF002", "KOPIS_PF002");

        // Then: 재시도 없음(1회 호출) + 트랜잭션/저장 미실행
        verify(restTemplate, times(1)).exchange(
                any(URI.class), eq(HttpMethod.GET), any(HttpEntity.class), eq(KopisDetailResponseDto.class));
        verifyNoInteractions(transactionTemplate);
        verify(performanceRepository, never()).save(any(Performance.class));
    }

    /**
     * [테스트 3] Fast-Skip 중복 공연 건너뛰기
     * - 무슨 테스트? 목록에 이미 DB 적재된 공연이 나오면 상세 API 호출 없이 건너뛰는지 검증.
     * - 왜 중요? 4순위 수집 파이프라인 최적화(재수집 시 외부 API 호출 0회)의 핵심 로직 보장.
     */
    @Test
    @DisplayName("목록 수집 시 이미 존재하는 공연은 상세 API 호출 없이 Fast-Skip한다")
    void fetchAndSaveKopisData_fastSkip() {
        // Given: 1페이지에 이미 존재하는 PF100 1건, 2페이지는 빈 목록(수집 종료)
        KopisListResponseDto page1 = mock(KopisListResponseDto.class);
        KopisListResponseDto.KopisItem item = mock(KopisListResponseDto.KopisItem.class);
        KopisListResponseDto page2 = mock(KopisListResponseDto.class);

        when(restTemplate.exchange(
                any(URI.class), eq(HttpMethod.GET), any(HttpEntity.class), eq(KopisListResponseDto.class)))
                .thenReturn(ResponseEntity.ok(page1))
                .thenReturn(ResponseEntity.ok(page2));
        when(page1.getItemList()).thenReturn(List.of(item));
        when(item.getMt20id()).thenReturn("PF100");
        when(page2.getItemList()).thenReturn(List.of());
        when(performanceRepository.existsByExternalId("KOPIS_PF100")).thenReturn(true);

        // When
        performanceBO.fetchAndSaveKopisData("20261201", "20261231");

        // Then: 목록 조회 2회, 상세 조회 0회, 트랜잭션 진입 0회
        verify(restTemplate, times(2)).exchange(
                any(URI.class), eq(HttpMethod.GET), any(HttpEntity.class), eq(KopisListResponseDto.class));
        verify(restTemplate, never()).exchange(
                any(URI.class), eq(HttpMethod.GET), any(HttpEntity.class), eq(KopisDetailResponseDto.class));
        verifyNoInteractions(transactionTemplate);
    }
}