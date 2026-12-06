package com.example.backend.service;

import com.example.backend.constants.ExceptionStatus;
import com.example.backend.constants.ExceptionType;
import com.example.backend.constants.OrderStatus;
import com.example.backend.constants.RouteStatus;
import com.example.backend.dao.DeliveryRecordsDAO;
import com.example.backend.dao.ExceptionCasesDAO;
import com.example.backend.dao.OrdersDAO;
import com.example.backend.dao.RoutesDAO;
import com.example.backend.entity.ExceptionCasesEntity;
import com.example.backend.entity.OrderItemsEntity;
import com.example.backend.entity.OrdersEntity;
import com.example.backend.entity.RoutesEntity;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DeliveryExceptionServiceTest {
    private final OrdersDAO orders = mock(OrdersDAO.class);
    private final ExceptionCasesDAO exceptions = mock(ExceptionCasesDAO.class);
    private final DeliveryRecordsDAO deliveries = mock(DeliveryRecordsDAO.class);
    private final RoutesDAO routes = mock(RoutesDAO.class);
    private final DeliveryExceptionService service = new DeliveryExceptionService(exceptions, deliveries, orders, routes);

    @Test
    void expiredOrderKeepsItsDriverAndGetsANewNumberForSupervisorReview() {
        LocalDateTime midnight = LocalDate.of(2026, 12, 6).atStartOfDay();
        OrdersEntity source = order(31L, "DO-31", midnight.toLocalDate().minusDays(1), OrderStatus.LOADED);
        source.setRouteId(9L);
        OrderItemsEntity milk = new OrderItemsEntity();
        milk.setItemName("鮮乳");
        milk.setExpectedQuantity(12);
        milk.setLoadedQuantity(12);
        source.addItem(milk);
        RoutesEntity originalRoute = new RoutesEntity();
        originalRoute.setDriverId(7L);
        when(routes.findById(9L)).thenReturn(Optional.of(originalRoute));
        when(orders.findExpiredForUpdate(eq(midnight.toLocalDate()), anyCollection())).thenReturn(List.of(source));
        when(orders.save(any(OrdersEntity.class))).thenAnswer(invocation -> {
            OrdersEntity row = invocation.getArgument(0);
            if (row.getId() == null) row.setId(32L);
            return row;
        });

        service.queueDueCases(midnight);

        ArgumentCaptor<ExceptionCasesEntity> event = ArgumentCaptor.forClass(ExceptionCasesEntity.class);
        verify(exceptions).save(event.capture());
        var incident = event.getValue();
        assertEquals(ExceptionType.UNSETTLED_ORDER, incident.getType());
        assertEquals(ExceptionStatus.OPEN, incident.getStatus());
        assertEquals(31L, incident.getOrderId());
        assertEquals(32L, incident.getFollowUpOrderId());
        assertEquals(7L, incident.getAssignedDriverId());
        assertEquals(midnight, incident.getQueuedAt());

        ArgumentCaptor<OrdersEntity> written = ArgumentCaptor.forClass(OrdersEntity.class);
        verify(orders, times(2)).save(written.capture());
        var newOrder = written.getAllValues().getFirst();
        assertNotEquals(source.getOrderNumber(), newOrder.getOrderNumber());
        assertEquals(OrderStatus.PENDING_CONFIRM, newOrder.getStatus());
        assertEquals(midnight.toLocalDate(), newOrder.getDeliveryDate());
        assertNull(newOrder.getAssignedDriverId());
        assertEquals(12, newOrder.getItems().getFirst().getExpectedQuantity());
        assertNull(newOrder.getItems().getFirst().getLoadedQuantity());
        assertEquals(OrderStatus.FAILED, source.getStatus());
        assertEquals(7L, source.getAssignedDriverId());
        assertEquals(9L, source.getRouteId());
        assertEquals(midnight.toLocalDate().minusDays(1), source.getDeliveryDate());
    }

    @Test
    void supervisorConfirmationReleasesNewNumberForDispatchOnTheNextUnpublishedDate() {
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Taipei"));
        OrdersEntity source = order(31L, "DO-31", today.minusDays(1), OrderStatus.FAILED);
        OrdersEntity followUp = RedeliveryOrder.from(source, "UD", today);
        followUp.setId(32L);
        String newOrderNumber = followUp.getOrderNumber();
        ExceptionCasesEntity incident = new ExceptionCasesEntity();
        incident.setType(ExceptionType.UNSETTLED_ORDER);
        incident.setOrderId(source.getId());
        incident.setFollowUpOrderId(followUp.getId());
        incident.setReviewAvailableAt(today.atStartOfDay());
        RoutesEntity published = new RoutesEntity();
        published.setStatus(RouteStatus.PUBLISHED);
        when(exceptions.findForUpdate(1L)).thenReturn(Optional.of(incident));
        when(orders.findForUpdate(followUp.getId())).thenReturn(Optional.of(followUp));
        when(orders.findById(source.getId())).thenReturn(Optional.of(source));
        when(orders.findById(followUp.getId())).thenReturn(Optional.of(followUp));
        when(routes.findByDateAndWarehouseId(today, source.getWarehouseId())).thenReturn(List.of(published));

        var response = service.confirm(1L, "主管");

        assertEquals(ExceptionStatus.CLOSED, response.getStatus());
        assertEquals(source.getOrderNumber(), response.getSourceOrderNumber());
        assertEquals(newOrderNumber, response.getFollowUpOrderNumber());
        assertEquals(OrderStatus.CONFIRMED, response.getFollowUpOrderStatus());
        assertEquals(today.plusDays(1), response.getFollowUpDeliveryDate());
        assertNull(followUp.getRouteId());
        assertEquals(OrderStatus.FAILED, source.getStatus());
        verify(orders).save(followUp);
    }

    @Test
    void noSignatureKeepsItsPublicNumberAndIsReleasedAtSix() {
        LocalDateTime six = LocalDate.of(2026, 12, 6).atTime(6, 0);
        OrdersEntity source = order(41L, "DO-41", six.toLocalDate().minusDays(1), OrderStatus.NO_SIGNATURE);
        OrdersEntity followUp = RedeliveryOrder.from(source, "NR", six.toLocalDate(), 81L);
        followUp.setId(42L);
        followUp.setDisplayOrderNumber(source.getDisplayOrderNumber());
        ExceptionCasesEntity incident = new ExceptionCasesEntity();
        incident.setType(ExceptionType.NO_SIGNATURE);
        incident.setOrderId(41L);
        incident.setFollowUpOrderId(42L);
        incident.setQueuedAt(six.minusHours(5));
        incident.setReviewAvailableAt(six);
        when(exceptions.findDueForUpdate(ExceptionStatus.OPEN, six)).thenReturn(List.of(incident));
        when(orders.findForUpdate(42L)).thenReturn(Optional.of(followUp));

        service.queueDueCases(six.minusMinutes(1));
        assertEquals(OrderStatus.PENDING_CONFIRM, followUp.getStatus());
        assertEquals(ExceptionStatus.OPEN, incident.getStatus());
        verify(orders, never()).save(any());

        service.queueDueCases(six);
        assertEquals(OrderStatus.CONFIRMED, followUp.getStatus());
        assertEquals(six.toLocalDate(), followUp.getDeliveryDate());
        assertEquals(source.getOrderNumber(), followUp.getDisplayOrderNumber());
        assertNotEquals(source.getOrderNumber(), followUp.getOrderNumber());
        assertEquals(ExceptionStatus.CLOSED, incident.getStatus());
        assertEquals(six, incident.getHandledAt());
        assertEquals(OrderStatus.NO_SIGNATURE, source.getStatus());
        assertNotEquals(followUp.getOrderNumber(),
                RedeliveryOrder.from(source, "NR", six.toLocalDate(), 82L).getOrderNumber());
    }

    private OrdersEntity order(Long id, String number, LocalDate date, OrderStatus status) {
        OrdersEntity order = new OrdersEntity();
        order.setId(id);
        order.setOrderNumber(number);
        order.setDeliveryDate(date);
        order.setStoreId(2L);
        order.setWarehouseId(3L);
        order.setBoxCount(12);
        order.setStatus(status);
        return order;
    }
}
