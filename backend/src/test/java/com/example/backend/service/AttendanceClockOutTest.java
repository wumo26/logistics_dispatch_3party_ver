package com.example.backend.service;

import com.example.backend.constants.AttendanceStatus;
import com.example.backend.constants.OrderStatus;
import com.example.backend.constants.RouteStatus;
import com.example.backend.dao.*;
import com.example.backend.entity.AttendanceRecordsEntity;
import com.example.backend.entity.DriverShiftsEntity;
import com.example.backend.entity.MileageLogsEntity;
import com.example.backend.entity.OrdersEntity;
import com.example.backend.entity.RoutesEntity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AttendanceClockOutTest {

    private static final long DRIVER_ID = 1L;
    private static final long ROUTE_ID = 1104L;

    private final AttendanceRecordsDAO attendanceDao = mock(AttendanceRecordsDAO.class);
    private final DriverShiftsDAO shifts = mock(DriverShiftsDAO.class);
    private final MileageLogsDAO mileageDao = mock(MileageLogsDAO.class);
    private final RoutesDAO routes = mock(RoutesDAO.class);
    private final OrdersDAO orders = mock(OrdersDAO.class);
    private final WarehouseProximityService proximity = mock(WarehouseProximityService.class);
    private final DriversDAO drivers = mock(DriversDAO.class);
    private final DriverTasksService driverTasks = new DriverTasksService(drivers, routes, orders,
            mock(WarehousesDAO.class), mock(VehiclesDAO.class), mock(StoresDAO.class),
            mock(PreTripInspectionService.class), mileageDao);
    private final AttendanceService service = new AttendanceService(attendanceDao, shifts,
            mock(ScheduleMonthsDAO.class), drivers, mileageDao, mock(EmergencyLeaveRequestsDAO.class),
            proximity, driverTasks, mock(DriverLeaveRequestsDAO.class));
    private final AttendanceRecordsEntity attendance = new AttendanceRecordsEntity();

    @BeforeEach
    void setUp() {
        LocalDateTime now = LocalDateTime.now(ZoneId.of("Asia/Taipei"));
        attendance.setDriverId(DRIVER_ID);
        attendance.setDriverShiftId(9L);
        attendance.setWorkDate(now.toLocalDate());
        attendance.setClockInAt(now.minusHours(1));
        attendance.setStatus(AttendanceStatus.WORKING);
        when(attendanceDao.findForUpdate(eq(DRIVER_ID), any(LocalDate.class))).thenReturn(Optional.of(attendance));
        when(attendanceDao.save(attendance)).thenReturn(attendance);
        when(shifts.findById(9L)).thenReturn(Optional.of(new DriverShiftsEntity()));
    }

    @Test
    void shiftWithoutAssignedDeliveryCanEndWithoutMileageOrRouteGps() {
        var result = service.clockOut(DRIVER_ID);

        assertEquals(AttendanceStatus.CLOCKED_OUT, result.getStatus());
        assertNotNull(result.getClockOutAt());
        assertFalse(result.getGpsAllowed());
        verifyNoInteractions(proximity);
        verify(mileageDao, never()).save(any());
    }

    @Test
    void completedLegacyDeliveryCanEndAtTheOriginalWarehouseWithoutInventingMileage() {
        assignedOrder(RouteStatus.PUBLISHED, OrderStatus.COMPLETED);
        when(orders.hasDeliveryOutcome(eq(ROUTE_ID), eq(DRIVER_ID), anyCollection(), any(), any())).thenReturn(true);

        assertEquals(AttendanceStatus.CLOCKED_OUT, service.clockOut(DRIVER_ID).getStatus());
        verify(proximity).requireWithinWarehouseRadius(eq(DRIVER_ID), eq(ROUTE_ID), any());
        verify(mileageDao, never()).save(any());
    }

    @Test
    void completedLegacyDeliveryStillRequiresDepotProximity() {
        assignedOrder(RouteStatus.PUBLISHED, OrderStatus.COMPLETED);
        when(orders.hasDeliveryOutcome(eq(ROUTE_ID), eq(DRIVER_ID), anyCollection(), any(), any())).thenReturn(true);
        when(proximity.requireWithinWarehouseRadius(eq(DRIVER_ID), eq(ROUTE_ID), any()))
                .thenThrow(new IllegalArgumentException("超出倉庫範圍"));

        assertEquals("超出倉庫範圍", assertThrows(IllegalArgumentException.class, () -> service.clockOut(DRIVER_ID)).getMessage());
        verify(attendanceDao, never()).save(any());
    }

    @Test
    void unfinishedPublishedDeliveryOrWithdrawnCargoBothPreventClockOut() {
        assignedOrder(RouteStatus.PUBLISHED, OrderStatus.CONFIRMED);
        assertThrows(IllegalArgumentException.class, () -> service.clockOut(DRIVER_ID));

        assignedOrder(RouteStatus.DRAFT, OrderStatus.IN_DELIVERY);
        assertThrows(IllegalArgumentException.class, () -> service.clockOut(DRIVER_ID));
        verify(attendanceDao, never()).save(any());
    }

    @Test
    void actualDepartureStillRequiresReturnToBeRecorded() {
        var log = new MileageLogsEntity();
        log.setRouteId(ROUTE_ID);
        log.setStartTime(attendance.getClockInAt());
        when(mileageDao.findForUpdate(eq(DRIVER_ID), any(LocalDate.class))).thenReturn(Optional.of(log));

        assertTrue(assertThrows(IllegalArgumentException.class, () -> service.clockOut(DRIVER_ID))
                .getMessage().contains("收車"));
        verify(attendanceDao, never()).save(any());
        verifyNoInteractions(proximity);

        log.setEndTime(attendance.getClockInAt().plusMinutes(30));
        assertEquals(AttendanceStatus.CLOCKED_OUT, service.clockOut(DRIVER_ID).getStatus());
        verify(proximity).requireWithinWarehouseRadius(eq(DRIVER_ID), eq(ROUTE_ID), any());
    }

    private void assignedOrder(RouteStatus routeStatus, OrderStatus orderStatus) {
        var route = new RoutesEntity();
        route.setId(ROUTE_ID);
        route.setStatus(routeStatus);
        var order = new OrdersEntity();
        order.setStatus(orderStatus);
        when(routes.findByDateAndDriverIdOrderByIdAsc(any(LocalDate.class), eq(DRIVER_ID))).thenReturn(List.of(route));
        when(orders.findByRouteIdOrderBySequence(ROUTE_ID)).thenReturn(List.of(order));
    }
}
