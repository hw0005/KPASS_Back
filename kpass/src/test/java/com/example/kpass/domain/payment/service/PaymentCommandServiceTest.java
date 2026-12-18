package com.example.kpass.domain.payment.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

import com.example.kpass.domain.cart.repo.CartRepository;
import com.example.kpass.domain.member.entity.Member;
import com.example.kpass.domain.payment.entity.Payment;
import com.example.kpass.domain.payment.repository.PaymentRepository;
import com.example.kpass.domain.reservation.dto.ReservationDtos.ConfirmPaymentRequest;
import com.example.kpass.domain.reservation.dto.ReservationDtos.ConfirmPaymentResponse;
import com.example.kpass.domain.reservation.entity.Reservation;
import com.example.kpass.domain.reservation.entity.ReservationItem;
import com.example.kpass.domain.reservation.entity.ReservationStatus;
import com.example.kpass.domain.reservation.repository.ReservationRepository;

/**
 * [2단계 핵심 단위 테스트] PaymentCommandService (결제 승인 · 멱등성 락 · 보상 취소)
 * - 실제 토스 PG, Redis, MySQL 없이 Mockito로 핵심 분기 4개만 검증한다.
 */
@ExtendWith(MockitoExtension.class)
class PaymentCommandServiceTest {

    @Mock
    private CartRepository cartRepository;

    @Mock
    private StringRedisTemplate stringRedisTemplate;

    @Mock
    private ValueOperations<String, String> valueOperations;

    // RestClient 체이닝(post -> uri -> body -> retrieve) 단계별 가짜 객체
    @Mock
    private RestClient tossRestClient;

    @Mock
    private RestClient.RequestBodyUriSpec requestBodyUriSpec;

    @Mock
    private RestClient.RequestBodySpec requestBodySpec;

    @Mock
    private RestClient.ResponseSpec responseSpec;

    @Mock
    private TransactionTemplate transactionTemplate;

    @Mock
    private ReservationRepository reservationRepository;

    @Mock
    private PaymentRepository paymentRepository;

    @InjectMocks
    private PaymentCommandService paymentCommandService;

    // setter 없는 요청 DTO에 private 필드를 채우는 헬퍼
    private ConfirmPaymentRequest createRequest(String paymentKey, String orderId, int amount) {
        ConfirmPaymentRequest request = new ConfirmPaymentRequest();
        ReflectionTestUtils.setField(request, "paymentKey", paymentKey);
        ReflectionTestUtils.setField(request, "orderId", orderId);
        ReflectionTestUtils.setField(request, "amount", amount);
        return request;
    }

    // 결제 가능한 PENDING 상태의 실제 Reservation 엔티티 생성 헬퍼
    private Reservation createPendingReservation(Long memberId, int totalPrice, Long cartId) {
        Member member = mock(Member.class);
        when(member.getId()).thenReturn(memberId);

        Reservation reservation = Reservation.builder()
                .member(member)
                .orderName("테스트 뮤지컬")
                .ticketQuantity(2)
                .totalPrice(totalPrice)
                .expiredAt(LocalDateTime.now().plusMinutes(5))
                .build();
        ReflectionTestUtils.setField(reservation, "id", 10L);

        if (cartId != null) {
            ReservationItem item = mock(ReservationItem.class);
            when(item.getCartId()).thenReturn(cartId);
            reservation.addReservationItem(item);
        }
        return reservation;
    }

    // TransactionTemplate.execute() 내부 콜백이 실제로 실행되도록 흉내내는 헬퍼
    private void stubTransactionExecution() {
        when(transactionTemplate.execute(any())).thenAnswer(invocation -> {
            TransactionCallback<ConfirmPaymentResponse> callback = invocation.getArgument(0);
            return callback.doInTransaction(mock(TransactionStatus.class));
        });
    }

    /**
     * [테스트 1] 정상 승인 + 동일 UUID Lua 락 해제
     * - 무슨 테스트? 승인 성공 시 Payment 저장·장바구니 삭제·CONFIRMED 전이가 되고,
     *               SETNX에 넣었던 것과 정확히 같은 UUID로 Lua 해제를 호출하는지 검증.
     * - 왜 중요? 1단계에서 고친 "타 스레드 락 오삭제 방지(UUID + Lua)" 동작 보장.
     */
    @Test
    @DisplayName("정상 승인 시 동일 UUID로 Lua 락 해제, Payment 저장, 장바구니 삭제를 수행한다")
    void confirmPayment_success_sameUuidUnlockedAndCartDeleted() {
        // Given
        ConfirmPaymentRequest request = createRequest("pay_key_1", "ORDER_1", 100000);
        Reservation reservation = createPendingReservation(1L, 100000, 55L);
        String lockKey = "pay:lock:ORDER_1";

        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.setIfAbsent(eq(lockKey), anyString(), eq(Duration.ofSeconds(30)))).thenReturn(true);
        when(paymentRepository.existsByPaymentKey("pay_key_1")).thenReturn(false);
        when(reservationRepository.findByOrderUidWithDetails("ORDER_1")).thenReturn(Optional.of(reservation));

        when(tossRestClient.post()).thenReturn(requestBodyUriSpec);
        when(requestBodyUriSpec.uri("/confirm")).thenReturn(requestBodySpec);
        when(requestBodySpec.body(anyMap())).thenReturn(requestBodySpec);
        when(requestBodySpec.retrieve()).thenReturn(responseSpec);
        when(responseSpec.body(Map.class)).thenReturn(Map.of("method", "간편결제"));

        stubTransactionExecution();
        when(stringRedisTemplate.execute(ArgumentMatchers.<RedisScript<Long>>any(), eq(List.of(lockKey)), anyString()))
                .thenReturn(1L);

        // When
        ConfirmPaymentResponse response = paymentCommandService.confirmPayment(1L, request);

        // Then: 응답 및 DB 저장/삭제 검증
        assertEquals(10L, response.getReservationId());
        assertEquals(100000, response.getAmount());
        assertEquals("CONFIRMED", response.getStatus());
        assertEquals("간편결제", response.getMethod());
        assertEquals(ReservationStatus.CONFIRMED, reservation.getStatus());
        verify(paymentRepository, times(1)).save(any(Payment.class));
        verify(cartRepository, times(1)).deleteAllByIdInBatch(List.of(55L));

        // 락 획득 때 생성한 UUID와 해제 때 넘긴 UUID가 동일한지 확인
        ArgumentCaptor<String> lockValueCaptor = ArgumentCaptor.forClass(String.class);
        verify(valueOperations).setIfAbsent(eq(lockKey), lockValueCaptor.capture(), eq(Duration.ofSeconds(30)));
        verify(stringRedisTemplate).execute(
                ArgumentMatchers.<RedisScript<Long>>any(), eq(List.of(lockKey)), eq(lockValueCaptor.getValue()));
    }

    /**
     * [테스트 2] 따닥(중복 클릭) 1차 Redis 락 차단
     * - 무슨 테스트? 선행 요청이 락을 잡아 setIfAbsent가 false일 때,
     *               토스 API·DB 조회·남의 락 해제(execute)를 전혀 안 하고 즉시 막는지 검증.
     */
    @Test
    @DisplayName("Redis 락 획득 실패(중복 클릭) 시 PG 호출 및 락 해제 없이 즉시 예외를 던진다")
    void confirmPayment_duplicateLock_failsFastWithoutCallingTossOrUnlock() {
        // Given
        ConfirmPaymentRequest request = createRequest("pay_key_2", "ORDER_2", 100000);
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.setIfAbsent(eq("pay:lock:ORDER_2"), anyString(), eq(Duration.ofSeconds(30))))
                .thenReturn(false);

        // When & Then
        assertThrows(IllegalStateException.class, () -> paymentCommandService.confirmPayment(1L, request));
        verifyNoInteractions(paymentRepository, reservationRepository, tossRestClient, transactionTemplate, cartRepository);
        verify(stringRedisTemplate, never())
                .execute(ArgumentMatchers.<RedisScript<Long>>any(), anyList(), anyString());
    }

    /**
     * [테스트 3] 토스 승인 후 DB 저장 실패 시 보상 취소
     * - 무슨 테스트? 카드 승인은 됐는데 우리 DB 저장이 터지면,
     *               토스 취소 API(/cancel)를 자동 호출하고 원래 예외를 전파하는지 검증.
     */
    @Test
    @DisplayName("토스 승인 후 DB 저장 실패 시 토스 보상 취소 API를 호출하고 원래 예외를 전파한다")
    void confirmPayment_dbFailureAfterTossApproval_callsCancelApiAndRethrows() {
        // Given
        ConfirmPaymentRequest request = createRequest("pay_comp", "ORDER_4", 100000);
        Reservation reservation = createPendingReservation(1L, 100000, null);
        String lockKey = "pay:lock:ORDER_4";

        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.setIfAbsent(eq(lockKey), anyString(), eq(Duration.ofSeconds(30)))).thenReturn(true);
        when(paymentRepository.existsByPaymentKey("pay_comp")).thenReturn(false);
        when(reservationRepository.findByOrderUidWithDetails("ORDER_4")).thenReturn(Optional.of(reservation));

        when(tossRestClient.post()).thenReturn(requestBodyUriSpec);
        when(requestBodyUriSpec.uri("/confirm")).thenReturn(requestBodySpec);
        when(requestBodyUriSpec.uri(eq("/{paymentKey}/cancel"), eq("pay_comp"))).thenReturn(requestBodySpec);
        when(requestBodySpec.body(anyMap())).thenReturn(requestBodySpec);
        when(requestBodySpec.retrieve()).thenReturn(responseSpec);
        when(responseSpec.body(Map.class)).thenReturn(Map.of("method", "카드"));
        when(responseSpec.toBodilessEntity()).thenReturn(ResponseEntity.ok().build());

        stubTransactionExecution();
        when(paymentRepository.save(any(Payment.class))).thenThrow(new RuntimeException("DB 저장 실패"));
        when(stringRedisTemplate.execute(ArgumentMatchers.<RedisScript<Long>>any(), eq(List.of(lockKey)), anyString()))
                .thenReturn(1L);

        // When & Then
        assertThrows(RuntimeException.class, () -> paymentCommandService.confirmPayment(1L, request));
        verify(requestBodyUriSpec, times(1)).uri(eq("/{paymentKey}/cancel"), eq("pay_comp"));
        verify(responseSpec, times(1)).toBodilessEntity();
        verify(stringRedisTemplate, times(1))
                .execute(ArgumentMatchers.<RedisScript<Long>>any(), eq(List.of(lockKey)), anyString());
    }

    /**
     * [테스트 4] 승인~커밋 사이 예매 만료 발생 시 보상 취소 (회귀 테스트)
     * - 무슨 테스트? 토스 승인 직전엔 PENDING이었는데 DB 확정 재조회 때 EXPIRED로 바뀌어 있으면
     *               예매를 되살리지 않고 예외 + 토스 자동 취소로 안전하게 막는지 검증.
     */
    @Test
    @DisplayName("토스 승인 후 트랜잭션 재조회 시 예매가 EXPIRED 상태면 보상 취소 API를 호출한다")
    void confirmPayment_expiredBeforeCommit_triggersTossCancel() {
        // Given: 1차 조회(검증)는 PENDING, 2차 조회(확정)는 EXPIRED
        ConfirmPaymentRequest request = createRequest("pay_exp", "ORDER_6", 100000);
        Reservation pendingReservation = createPendingReservation(1L, 100000, null);
        Reservation expiredReservation = Reservation.builder()
                .member(pendingReservation.getMember())
                .orderName("테스트 뮤지컬")
                .ticketQuantity(2)
                .totalPrice(100000)
                .expiredAt(LocalDateTime.now().plusMinutes(5))
                .build();
        expiredReservation.expire();

        String lockKey = "pay:lock:ORDER_6";

        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.setIfAbsent(eq(lockKey), anyString(), eq(Duration.ofSeconds(30)))).thenReturn(true);
        when(paymentRepository.existsByPaymentKey("pay_exp")).thenReturn(false);
        when(reservationRepository.findByOrderUidWithDetails("ORDER_6"))
                .thenReturn(Optional.of(pendingReservation), Optional.of(expiredReservation));

        when(tossRestClient.post()).thenReturn(requestBodyUriSpec);
        when(requestBodyUriSpec.uri("/confirm")).thenReturn(requestBodySpec);
        when(requestBodyUriSpec.uri(eq("/{paymentKey}/cancel"), eq("pay_exp"))).thenReturn(requestBodySpec);
        when(requestBodySpec.body(anyMap())).thenReturn(requestBodySpec);
        when(requestBodySpec.retrieve()).thenReturn(responseSpec);
        when(responseSpec.body(Map.class)).thenReturn(Map.of("method", "카드"));
        when(responseSpec.toBodilessEntity()).thenReturn(ResponseEntity.ok().build());

        stubTransactionExecution();
        when(stringRedisTemplate.execute(ArgumentMatchers.<RedisScript<Long>>any(), eq(List.of(lockKey)), anyString()))
                .thenReturn(1L);

        // When & Then
        assertThrows(IllegalStateException.class, () -> paymentCommandService.confirmPayment(1L, request));
        verify(paymentRepository, never()).save(any(Payment.class));
        verify(requestBodyUriSpec, times(1)).uri(eq("/{paymentKey}/cancel"), eq("pay_exp"));
        verify(responseSpec, times(1)).toBodilessEntity();
        verify(stringRedisTemplate, times(1))
                .execute(ArgumentMatchers.<RedisScript<Long>>any(), eq(List.of(lockKey)), anyString());
    }
}