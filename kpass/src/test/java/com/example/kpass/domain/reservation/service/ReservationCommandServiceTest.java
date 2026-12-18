package com.example.kpass.domain.reservation.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import com.example.kpass.domain.cart.repo.CartRepository;
import com.example.kpass.domain.coupon.entity.Coupon;
import com.example.kpass.domain.coupon.entity.MemberCoupon;
import com.example.kpass.domain.coupon.repository.MemberCouponRepository;
import com.example.kpass.domain.member.entity.Member;
import com.example.kpass.domain.member.repository.MemberRepository;
import com.example.kpass.domain.performance.entity.Performance;
import com.example.kpass.domain.performance.entity.PerformanceSeatPrice;
import com.example.kpass.domain.performance.repository.PerformanceRepository;
import com.example.kpass.domain.performance.repository.PerformanceSeatPriceRepository;
import com.example.kpass.domain.reservation.dto.ReservationDtos.CreateReservationRequest;
import com.example.kpass.domain.reservation.dto.ReservationDtos.CreateReservationResponse;
import com.example.kpass.domain.reservation.dto.ReservationDtos.ReservationItemRequest;
import com.example.kpass.domain.reservation.entity.Reservation;
import com.example.kpass.domain.reservation.entity.ReservationItem;
import com.example.kpass.domain.reservation.repository.ReservationRepository;

/**
 * [2단계 핵심 단위 테스트] ReservationCommandService (다건 예매 · 취소 · Redisson MultiLock)
 * - 실제 Redis/MySQL 없이 데드락 방지 정렬, 락-트랜잭션 경계, 금액 검증, 중복 취소 방어 4개만 검증한다.
 */
@ExtendWith(MockitoExtension.class)
class ReservationCommandServiceTest {

    @Mock
    private RedissonClient redissonClient;

    @Mock
    private RLock multiLock;

    @Mock
    private TransactionTemplate transactionTemplate;

    @Mock
    private MemberRepository memberRepository;

    @Mock
    private PerformanceRepository performanceRepository;

    @Mock
    private PerformanceSeatPriceRepository performanceSeatPriceRepository;

    @Mock
    private MemberCouponRepository memberCouponRepository;

    @Mock
    private ReservationRepository reservationRepository;

    @Mock
    private CartRepository cartRepository;

    @InjectMocks
    private ReservationCommandService reservationCommandService;

    // 예매 상세 요청 DTO 생성 헬퍼
    private ReservationItemRequest createItemReq(Long perfId, Long seatPriceId, int qty, Long cartId) {
        ReservationItemRequest item = new ReservationItemRequest();
        item.setPerformanceId(perfId);
        item.setSeatPriceId(seatPriceId);
        item.setQuantity(qty);
        item.setCartId(cartId);
        return item;
    }

    // 리턴값 있는 transactionTemplate.execute() 콜백 실행 헬퍼
    private void stubTransactionExecute() {
        when(transactionTemplate.execute(any())).thenAnswer(invocation -> {
            TransactionCallback<CreateReservationResponse> callback = invocation.getArgument(0);
            return callback.doInTransaction(mock(TransactionStatus.class));
        });
    }

    // 리턴값 없는 transactionTemplate.executeWithoutResult() 콜백 실행 헬퍼
    private void stubTransactionExecuteWithoutResult() {
        doAnswer(invocation -> {
            Consumer<TransactionStatus> action = invocation.getArgument(0);
            action.accept(mock(TransactionStatus.class));
            return null;
        }).when(transactionTemplate).executeWithoutResult(any());
    }

    /**
     * [테스트 1] 오름차순 MultiLock 정렬 + [락 획득 -> 커밋 -> 락 해제] 순서
     * - 무슨 테스트? 역순(20번, 10번)으로 들어와도 seat:10 -> seat:20 -> memberCoupon:5 순으로 정렬해 락을 잡고,
     *               DB 트랜잭션이 끝난 뒤에만 unlock()을 호출하는지 InOrder로 검증.
     */
    @Test
    @DisplayName("예매 생성 시 역순 좌석 ID를 오름차순 정렬해 MultiLock 획득 -> 트랜잭션 -> 해제 순서로 실행한다")
    void createHoldResponse_sortedMultiLockAndOrder_success() throws Exception {
        // Given: (5만원x2 + 3만원x1) - 쿠폰 1만원 = 12만원
        CreateReservationRequest request = new CreateReservationRequest();
        request.setItems(List.of(
                createItemReq(1L, 20L, 2, null),
                createItemReq(1L, 10L, 1, null)));
        request.setMemberCouponId(5L);
        request.setTotalPrice(120000);

        when(redissonClient.getLock(anyString())).thenReturn(mock(RLock.class));
        when(redissonClient.getMultiLock(any(RLock[].class))).thenReturn(multiLock);
        when(multiLock.tryLock(5, TimeUnit.SECONDS)).thenReturn(true);
        stubTransactionExecute();

        when(memberRepository.findById(1L)).thenReturn(Optional.of(mock(Member.class)));

        Coupon coupon = mock(Coupon.class);
        when(coupon.getDiscountAmount()).thenReturn(10000);
        MemberCoupon memberCoupon = mock(MemberCoupon.class);
        when(memberCoupon.getCoupon()).thenReturn(coupon);
        when(memberCouponRepository.findByIdWithCoupon(5L)).thenReturn(Optional.of(memberCoupon));

        Performance performance = mock(Performance.class);
        when(performance.getTitle()).thenReturn("테스트 뮤지컬");
        when(performanceRepository.findById(1L)).thenReturn(Optional.of(performance));

        PerformanceSeatPrice seat20 = mock(PerformanceSeatPrice.class);
        when(seat20.getPrice()).thenReturn(50000);
        when(seat20.getSeatType()).thenReturn("R석");
        when(performanceSeatPriceRepository.findById(20L)).thenReturn(Optional.of(seat20));

        PerformanceSeatPrice seat10 = mock(PerformanceSeatPrice.class);
        when(seat10.getPrice()).thenReturn(30000);
        when(seat10.getSeatType()).thenReturn("S석");
        when(performanceSeatPriceRepository.findById(10L)).thenReturn(Optional.of(seat10));

        when(reservationRepository.save(any(Reservation.class))).thenAnswer(invocation -> {
            Reservation r = invocation.getArgument(0);
            ReflectionTestUtils.setField(r, "id", 100L);
            return r;
        });

        // When
        CreateReservationResponse response = reservationCommandService.createHoldResponse(1L, request);

        // Then: 요약 응답 및 재고/쿠폰 차감 확인
        assertEquals(100L, response.getReservationId());
        assertEquals("테스트 뮤지컬 외 1건", response.getOrderName());
        assertEquals(3, response.getTicketQuantity());
        assertEquals(120000, response.getTotalPrice());
        verify(seat20).decreaseStock(2);
        verify(seat10).decreaseStock(1);
        verify(memberCoupon).use(1L);

        // 오름차순 락 생성 -> tryLock(Watchdog 활성) -> 트랜잭션 -> unlock 순서 엄수 확인
        InOrder order = inOrder(redissonClient, multiLock, transactionTemplate);
        order.verify(redissonClient).getLock("lock:seat:10");
        order.verify(redissonClient).getLock("lock:seat:20");
        order.verify(redissonClient).getLock("lock:memberCoupon:5");
        order.verify(redissonClient).getMultiLock(any(RLock[].class));
        order.verify(multiLock).tryLock(5, TimeUnit.SECONDS);
        order.verify(transactionTemplate).execute(any());
        order.verify(multiLock).unlock();
    }

    /**
     * [테스트 2] 락 획득 실패 시 미실행·미해제 안전성
     * - 무슨 테스트? 락 획득에 실패하면(isLocked=false) DB 트랜잭션도, 남의 락 unlock()도 호출하지 않는지 검증.
     */
    @Test
    @DisplayName("락 획득 실패 시 트랜잭션을 실행하지 않고 unlock도 호출하지 않는다")
    void createHoldResponse_lockFail_doesNotExecuteOrUnlock() throws Exception {
        // Given
        CreateReservationRequest request = new CreateReservationRequest();
        request.setItems(List.of(createItemReq(1L, 10L, 1, null)));
        request.setTotalPrice(30000);

        when(redissonClient.getLock("lock:seat:10")).thenReturn(mock(RLock.class));
        when(redissonClient.getMultiLock(any(RLock[].class))).thenReturn(multiLock);
        when(multiLock.tryLock(5, TimeUnit.SECONDS)).thenReturn(false);

        // When & Then
        assertThrows(IllegalStateException.class, () -> reservationCommandService.createHoldResponse(1L, request));
        verifyNoInteractions(transactionTemplate);
        verify(multiLock, never()).unlock();
    }

    /**
     * [테스트 3] 결제 금액 위변조 차단
     * - 무슨 테스트? 프론트가 실제 DB 단가(5만원) 대신 조작 금액(4만원)을 보내면 저장을 막고 락만 해제하는지 검증.
     */
    @Test
    @DisplayName("요청 금액이 서버 계산 금액과 다르면 저장하지 않고 락은 안전하게 해제한다")
    void createHoldResponse_totalPriceMismatch_throwsAndUnlocks() throws Exception {
        // Given
        CreateReservationRequest request = new CreateReservationRequest();
        request.setItems(List.of(createItemReq(1L, 10L, 1, null)));
        request.setTotalPrice(40000); // 실제 50000원

        when(redissonClient.getLock("lock:seat:10")).thenReturn(mock(RLock.class));
        when(redissonClient.getMultiLock(any(RLock[].class))).thenReturn(multiLock);
        when(multiLock.tryLock(5, TimeUnit.SECONDS)).thenReturn(true);
        stubTransactionExecute();

        when(memberRepository.findById(1L)).thenReturn(Optional.of(mock(Member.class)));
        when(performanceRepository.findById(1L)).thenReturn(Optional.of(mock(Performance.class)));

        PerformanceSeatPrice seat10 = mock(PerformanceSeatPrice.class);
        when(seat10.getPrice()).thenReturn(50000);
        when(seat10.getSeatType()).thenReturn("R석");
        when(performanceSeatPriceRepository.findById(10L)).thenReturn(Optional.of(seat10));

        // When & Then
        assertThrows(IllegalArgumentException.class, () -> reservationCommandService.createHoldResponse(1L, request));
        verify(reservationRepository, never()).save(any(Reservation.class));
        verify(multiLock, times(1)).unlock();
    }

    /**
     * [테스트 4] 중복 취소 시 재고·쿠폰 재복구(뻥튀기) 차단 (회귀 테스트)
     * - 무슨 테스트? 이미 CANCELLED인 예매에 취소 요청이 또 들어오면 예외로 막아
     *               재고와 쿠폰이 2번 원복되지 않는지 검증.
     */
    @Test
    @DisplayName("이미 취소(CANCELLED)된 예매를 다시 취소하면 예외를 던지고 재고·쿠폰을 복구하지 않는다")
    void cancelHoldRservation_alreadyCancelled_throwsWithoutRestore() throws Exception {
        // Given: 스냅샷은 PENDING, 락 획득 후 재조회한 target은 이미 CANCELLED
        Member member = mock(Member.class);
        when(member.getId()).thenReturn(1L);

        MemberCoupon memberCoupon = mock(MemberCoupon.class);
        when(memberCoupon.getId()).thenReturn(5L);

        PerformanceSeatPrice seat10 = mock(PerformanceSeatPrice.class);
        when(seat10.getId()).thenReturn(10L);
        ReservationItem item10 = mock(ReservationItem.class);
        when(item10.getSeatPrice()).thenReturn(seat10);

        Reservation snapshot = Reservation.builder()
                .member(member).memberCoupon(memberCoupon).orderName("공연")
                .ticketQuantity(1).totalPrice(50000).expiredAt(LocalDateTime.now().plusMinutes(5)).build();
        snapshot.addReservationItem(item10);

        Reservation target = Reservation.builder()
                .member(member).memberCoupon(memberCoupon).orderName("공연")
                .ticketQuantity(1).totalPrice(50000).expiredAt(LocalDateTime.now().plusMinutes(5)).build();
        target.cancel();

        String orderUid = snapshot.getOrderUid();
        when(reservationRepository.findByOrderUidWithDetails(orderUid))
                .thenReturn(Optional.of(snapshot), Optional.of(target));

        when(redissonClient.getLock(anyString())).thenReturn(mock(RLock.class));
        when(redissonClient.getMultiLock(any(RLock[].class))).thenReturn(multiLock);
        when(multiLock.tryLock(5, TimeUnit.SECONDS)).thenReturn(true);
        stubTransactionExecuteWithoutResult();

        // When & Then
        assertThrows(IllegalStateException.class,
                () -> reservationCommandService.cancelHoldReservation(1L, orderUid));
        verify(seat10, never()).increaseStcok(anyInt());
        verify(memberCoupon, never()).restore();
        verify(multiLock, times(1)).unlock();
    }
}