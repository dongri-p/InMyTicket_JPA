package com.example.dongri.inmyticket;

import java.util.List;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.example.dongri.inmyticket.domain.Member;
import com.example.dongri.inmyticket.domain.PgProvider;
import com.example.dongri.inmyticket.domain.Reservation;
import com.example.dongri.inmyticket.domain.ReservationStatus;

// 예약 상태가 허용된 순서로만 바뀌는지 (스프링 없이 도메인만 확인)
public class ReservationStatusTransitionTest {

    private final Reservation reservation = Reservation.createReservation(new Member(), List.of());

    @Test
    @DisplayName("예매 -> 결제 요청 -> 확정 -> 환불 요청 -> 취소 순서로 바뀐다")
    void normalFlow() {
        reservation.startPayment("key", PgProvider.DEMO);
        Assertions.assertEquals(ReservationStatus.PROCESSING, reservation.getStatus());
        reservation.confirm();
        reservation.startCancelling(1000);
        Assertions.assertEquals(ReservationStatus.CANCELLING, reservation.getStatus());
        reservation.cancel();

        Assertions.assertEquals(ReservationStatus.CANCELLED, reservation.getStatus());
        Assertions.assertNull(reservation.getCancellingRefundAmount());
    }

    @Test
    @DisplayName("결제 요청 중에는 취소할 수 없고, 되돌린 뒤에는 할 수 있다")
    void cannotCancelWhileProcessing() {
        reservation.startPayment("key", PgProvider.DEMO);
        Assertions.assertThrows(IllegalStateException.class, reservation::cancel);

        reservation.revertPayment();
        reservation.cancel();
        Assertions.assertEquals(ReservationStatus.CANCELLED, reservation.getStatus());
    }

    @Test
    @DisplayName("취소된 예약은 어떤 상태로도 바꿀 수 없다")
    void cancelledIsFinal() {
        reservation.cancel();

        Assertions.assertThrows(IllegalStateException.class, () -> reservation.startPayment("key", PgProvider.DEMO));
        Assertions.assertThrows(IllegalStateException.class, reservation::confirm);
        Assertions.assertThrows(IllegalStateException.class, () -> reservation.startCancelling(1000));
        Assertions.assertThrows(IllegalStateException.class, reservation::cancel);
    }

    @Test
    @DisplayName("결제하지 않은 예약은 환불을 시작할 수 없다")
    void cannotRefundUnpaid() {
        Assertions.assertThrows(IllegalStateException.class, () -> reservation.startCancelling(1000));
    }
}
