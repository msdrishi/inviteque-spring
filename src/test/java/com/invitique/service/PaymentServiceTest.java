package com.invitique.service;

import com.invitique.domain.model.Invite;
import com.invitique.domain.model.PaymentOrder;
import com.invitique.domain.model.User;
import com.invitique.domain.repository.CouponRepository;
import com.invitique.domain.repository.InviteRepository;
import com.invitique.domain.repository.PaymentOrderRepository;
import com.invitique.service.RazorpayGateway.GatewayOrder;
import com.invitique.service.RazorpayGateway.GatewayPayment;
import com.razorpay.RazorpayException;
import jakarta.persistence.EntityManager;
import org.json.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** A payment is recorded once, whoever reports it first, and only when Razorpay confirms it in full. */
class PaymentServiceTest {

    private static final long PRICE = 299900;

    private final InviteRepository invites = mock(InviteRepository.class);
    private final PaymentOrderRepository orders = mock(PaymentOrderRepository.class);
    private final RazorpayGateway razorpay = mock(RazorpayGateway.class);
    private final EntityManager em = mock(EntityManager.class);
    private final PaymentService service = new PaymentService(invites, orders, mock(CouponRepository.class), razorpay,
            mock(RsvpService.class), mock(EmailService.class), em,
            new TransactionTemplate(mock(PlatformTransactionManager.class)));

    private final Map<String, PaymentOrder> table = new HashMap<>();
    private Invite invite;

    @BeforeEach
    void setUp() throws Exception {
        invite = Invite.builder().id(UUID.randomUUID()).code("ABC234").templateId("chapel-of-grace")
                .user(User.builder().id(UUID.randomUUID()).build()).build();
        when(em.contains(any())).thenReturn(true);
        when(invites.findByCode("ABC234")).thenReturn(Optional.of(invite));
        when(orders.findById(any())).thenAnswer(i -> Optional.ofNullable(table.get(i.<String>getArgument(0))));
        when(orders.save(any())).thenAnswer(i -> {
            PaymentOrder o = i.getArgument(0);
            table.put(o.getOrderId(), o);
            return o;
        });
        when(orders.findByInviteIdOrderByCreatedAtDesc(invite.getId())).thenAnswer(i -> new ArrayList<>(table.values()));
    }

    private void open(String orderId, GatewayPayment... payments) throws RazorpayException {
        table.put(orderId, PaymentOrder.builder().orderId(orderId).inviteId(invite.getId()).amountPaise(PRICE)
                .wantsRsvp(true).expiresAt(Instant.now()).build());
        atRazorpay(orderId, "ABC234", payments);
    }

    private void atRazorpay(String orderId, String receipt, GatewayPayment... payments) throws RazorpayException {
        JSONObject notes = new JSONObject(Map.of("wantsRsvp", "true", "templatePaise", "249900"));
        when(razorpay.order(orderId)).thenReturn(new GatewayOrder(orderId, PRICE, receipt, notes));
        when(razorpay.paymentsOf(orderId)).thenReturn(List.of(payments));
    }

    private static GatewayPayment payment(String id, String orderId, String status, long amount) {
        return new GatewayPayment(id, orderId, amount, status, null);
    }

    @Test
    void recordsAPaymentTheBrowserNeverReported() throws Exception {
        open("order_1", payment("pay_1", "order_1", "captured", PRICE));

        assertThat(service.syncInvite(invite)).isTrue();

        assertThat(invite.getStatus()).isEqualTo(Invite.InviteStatus.PAID);
        assertThat(invite.getHasRsvp()).isTrue();
        assertThat(invite.getAmountPaid()).isEqualTo(2999.0);
        assertThat(table.get("order_1").getStatus()).isEqualTo(PaymentOrder.Status.PAID);
    }

    @Test
    void theSamePaymentReportedManyTimesCountsOnce() throws Exception {
        open("order_1", payment("pay_1", "order_1", "captured", PRICE));

        service.syncOrder("order_1");
        service.syncOrder("order_1");
        assertThat(service.syncOrder("order_1").paid()).isTrue();

        assertThat(invite.getAmountPaid()).isEqualTo(2999.0);
    }

    @Test
    void acceptsAPaymentMadeOnAnEarlierOrder() throws Exception {
        open("order_old", payment("pay_1", "order_old", "captured", PRICE));
        open("order_new");
        invite.setRazorpayOrderId("order_new");

        assertThat(service.syncInvite(invite)).isTrue();
        assertThat(invite.getRazorpayPaymentId()).isEqualTo("pay_1");
    }

    @Test
    void checksAnOrderOpenedBeforeOrdersWereTracked() throws Exception {
        invite.setRazorpayOrderId("order_legacy");
        atRazorpay("order_legacy", "ABC234", payment("pay_1", "order_legacy", "captured", PRICE));

        assertThat(service.syncInvite(invite)).isTrue();
        assertThat(invite.getStatus()).isEqualTo(Invite.InviteStatus.PAID);
    }

    @Test
    void doesNotCountAPaymentRecordedBeforeOrdersWereTracked() throws Exception {
        invite.setStatus(Invite.InviteStatus.PAID);
        invite.setRazorpayOrderId("order_legacy");
        invite.setRazorpayPaymentId("pay_1");
        invite.setAmountPaid(2999.0);
        atRazorpay("order_legacy", "ABC234", payment("pay_1", "order_legacy", "captured", PRICE));

        assertThat(service.syncOrder("order_legacy").paid()).isTrue();
        assertThat(invite.getAmountPaid()).isEqualTo(2999.0);
    }

    @Test
    void unpaidFailedAndRefundedStayUnpaid() throws Exception {
        open("order_none");
        open("order_wait", payment("pay_w", "order_wait", "created", PRICE));
        open("order_fail", new GatewayPayment("pay_f", "order_fail", PRICE, "failed", "Declined by bank"));
        open("order_back", payment("pay_r", "order_back", "refunded", PRICE));

        assertThat(service.syncOrder("order_none")).isEqualTo(new PaymentService.Check(false, false, null));
        assertThat(service.syncOrder("order_wait").processing()).isTrue();
        assertThat(service.syncOrder("order_fail").lastFailure()).isEqualTo("Declined by bank");
        assertThat(service.syncOrder("order_back").paid()).isFalse();
        assertThat(invite.getStatus()).isEqualTo(Invite.InviteStatus.DRAFT);
    }

    @Test
    void rejectsAWrongAmountOrAnotherInvitesOrder() throws Exception {
        open("order_1", payment("pay_1", "order_1", "captured", 100));
        assertThat(service.syncOrder("order_1").paid()).isFalse();

        GatewayOrder other = new GatewayOrder("order_2", PRICE, "ZZZ999", new JSONObject());
        assertThat(service.apply(invite, other, payment("pay_2", "order_2", "captured", PRICE), null)).isFalse();
        assertThat(invite.getStatus()).isEqualTo(Invite.InviteStatus.DRAFT);
    }

    @Test
    void oneUnreachableOrderDoesNotStopTheBackgroundCheck() throws Exception {
        open("order_1", payment("pay_1", "order_1", "captured", PRICE));
        PaymentOrder broken = PaymentOrder.builder().orderId("order_x").build();
        when(razorpay.isEnabled()).thenReturn(true);
        when(razorpay.paymentsOf("order_x")).thenThrow(new RazorpayException("down"));
        when(orders.findDueForCheck(any(), any(), any(), any())).thenReturn(List.of(broken, table.get("order_1")));

        service.checkOpenOrders();

        assertThat(invite.getStatus()).isEqualTo(Invite.InviteStatus.PAID);
    }
}
