package com.example.backend.service;

import com.example.backend.constants.OrderStatus;
import com.example.backend.constants.RouteStatus;
import com.example.backend.constants.ScheduleStatus;
import com.example.backend.constants.ShiftType;
import com.example.backend.dao.*;
import com.example.backend.entity.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 發布前檢查：司機、超載，以及司機當天的班表。
 *
 * <p>DAO 全部用 mock。每條路線是一台車、一位司機、一張訂單，2026-09 的月班表預設已發布。</p>
 */
class DispatchGuardServiceTest {

    private static final LocalDate DATE = LocalDate.of(2026, 9, 14);

    private final List<RoutesEntity> routes = new ArrayList<>();
    private final List<DriverShiftsEntity> shifts = new ArrayList<>();
    private final List<DriversEntity> drivers = new ArrayList<>();

    private RoutesDAO routesDAO;
    private OrdersDAO ordersDAO;
    private VehiclesDAO vehiclesDAO;
    private ScheduleMonthsDAO scheduleMonthsDAO;
    private DriverShiftsDAO driverShiftsDAO;
    private AttendanceRecordsDAO attendanceRecordsDAO;
    private DispatchGuardService guard;
    private LocalDate date;

    @BeforeEach
    void setUp() {
        routesDAO = mock(RoutesDAO.class);
        driverShiftsDAO = mock(DriverShiftsDAO.class);
        DriversDAO driversDAO = mock(DriversDAO.class);
        ordersDAO = mock(OrdersDAO.class);
        vehiclesDAO = mock(VehiclesDAO.class);
        scheduleMonthsDAO = mock(ScheduleMonthsDAO.class);
        attendanceRecordsDAO = mock(AttendanceRecordsDAO.class);

        when(driversDAO.findAllById(any())).thenReturn(drivers);
        givenPublishDate(DATE);

        guard = new DispatchGuardService(
                driverShiftsDAO, driversDAO, routesDAO, ordersDAO, vehiclesDAO, scheduleMonthsDAO, attendanceRecordsDAO);
    }

    @Test
    void 上班的司機可以派出() {
        givenDriver(1L, "王小明", true);
        givenShift(1L, ShiftType.WORK, null);
        givenRoute(10L, "TN-2001", 1L, 5, OrderStatus.CONFIRMED);

        assertDoesNotThrow(() -> guard.assertCanPublish(DATE));
    }

    @Test
    void 今日有待配送任務的草稿只能發布給已上班且尚未下班的司機() {
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Taipei"));
        givenPublishDate(today);
        givenDriver(1L, "王小明", true);
        givenShift(1L, ShiftType.WORK, null);
        givenRoute(10L, "TN-2001", 1L, 5, OrderStatus.CONFIRMED);

        assertTrue(publishFailure().contains("尚未打上班卡"));

        AttendanceRecordsEntity attendance = new AttendanceRecordsEntity();
        attendance.setClockInAt(today.atTime(8, 0));
        attendance.setClockOutAt(today.atTime(17, 0));
        when(attendanceRecordsDAO.findForUpdate(1L, today)).thenReturn(Optional.of(attendance));

        assertTrue(publishFailure().contains("已打下班卡"));

        attendance.setClockOutAt(null);
        assertDoesNotThrow(() -> guard.assertCanPublish(today));
    }

    @Test
    void 今日已發布或已完成的路線不重驗出勤() {
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Taipei"));
        givenPublishDate(today);
        givenDriver(1L, "王小明", true);
        givenDriver(2L, "張天明", true);
        givenShift(1L, ShiftType.WORK, null);
        givenShift(2L, ShiftType.WORK, null);
        givenRoute(10L, "TN-2001", 1L, 5, OrderStatus.CONFIRMED).setStatus(RouteStatus.PUBLISHED);
        givenRoute(11L, "TN-2002", 2L, 5, OrderStatus.COMPLETED);

        assertDoesNotThrow(() -> guard.assertCanPublish(today));
        verifyNoInteractions(attendanceRecordsDAO);
    }

    @Test
    void 未來路線可先發布且不驗證當天打卡() {
        LocalDate tomorrow = LocalDate.now(ZoneId.of("Asia/Taipei")).plusDays(1);
        givenPublishDate(tomorrow);
        givenDriver(1L, "王小明", true);
        givenShift(1L, ShiftType.WORK, null);
        givenRoute(10L, "TN-2001", 1L, 5, OrderStatus.CONFIRMED);

        assertDoesNotThrow(() -> guard.assertCanPublish(tomorrow));
        verifyNoInteractions(attendanceRecordsDAO);
    }

    @Test
    void 同一路線不能混入其他倉庫的訂單() {
        givenDriver(1L, "王小明", true);
        givenShift(1L, ShiftType.WORK, null);
        RoutesEntity route = givenRoute(10L, "TN-2001", 1L, 5, OrderStatus.CONFIRMED);
        route.setWarehouseId(1L);

        OrdersEntity wrongWarehouseOrder = new OrdersEntity();
        wrongWarehouseOrder.setRouteId(10L);
        wrongWarehouseOrder.setOrderNumber("DO-WRONG-WAREHOUSE");
        wrongWarehouseOrder.setWarehouseId(2L);
        wrongWarehouseOrder.setStatus(OrderStatus.CONFIRMED);
        wrongWarehouseOrder.setBoxCount(5);
        when(ordersDAO.findByRouteIdOrderBySequence(10L)).thenReturn(List.of(wrongWarehouseOrder));

        String message = publishFailure();

        assertTrue(message.contains("含有不同出貨倉庫的訂單：DO-WRONG-WAREHOUSE"), message);
    }

    @Test
    void 休假_請假_尚未安排都擋下_訊息有車牌與姓名() {
        givenDriver(1L, "王小明", true);
        givenDriver(2L, "李大華", true);
        givenDriver(3L, "陳阿明", true);
        givenShift(1L, ShiftType.DAY_OFF, null);
        givenShift(2L, ShiftType.LEAVE, "感冒");
        givenShift(3L, ShiftType.UNASSIGNED, null);
        givenRoute(10L, "TN-2001", 1L, 5, OrderStatus.CONFIRMED);
        givenRoute(11L, "TN-2002", 2L, 5, OrderStatus.CONFIRMED);
        givenRoute(12L, "TN-2003", 3L, 5, OrderStatus.CONFIRMED);

        String message = publishFailure();

        // 可以預派未來幾天，訊息要說是哪一天，不能只寫「今天」
        assertTrue(message.startsWith("2026-09-14 發布前檢查失敗："), message);
        assertTrue(message.contains("TN-2001（王小明）：當天休假"), message);
        assertTrue(message.contains("TN-2002（李大華）：當天請假（感冒）"), message);
        assertTrue(message.contains("TN-2003（陳阿明）：當天尚未安排"), message);
    }

    @Test
    void 當天沒有班次_擋下() {
        givenDriver(1L, "王小明", true);
        givenRoute(10L, "TN-2001", 1L, 5, OrderStatus.CONFIRMED);

        assertTrue(publishFailure().contains("TN-2001（王小明）：當天未排班"));
    }

    @Test
    void 帳號停用_即使當天上班也擋下() {
        givenDriver(1L, "王小明", false);
        givenShift(1L, ShiftType.WORK, null);
        givenRoute(10L, "TN-2001", 1L, 5, OrderStatus.CONFIRMED);

        assertTrue(publishFailure().contains("TN-2001（王小明）：帳號已停用"));
    }

    @Test
    void 月班表還是草稿_整體只列一次() {
        givenMonth(ScheduleStatus.DRAFT);
        givenDriver(1L, "王小明", true);
        givenDriver(2L, "李大華", true);
        givenShift(1L, ShiftType.WORK, null);
        givenShift(2L, ShiftType.WORK, null);
        givenRoute(10L, "TN-2001", 1L, 5, OrderStatus.CONFIRMED);
        givenRoute(11L, "TN-2002", 2L, 5, OrderStatus.CONFIRMED);

        String message = publishFailure();

        assertEquals(1, message.split("班表尚未發布", -1).length - 1, message);
        assertTrue(message.contains("2026-09 的班表尚未發布"), message);
    }

    @Test
    void 月班表不存在_也擋下() {
        when(scheduleMonthsDAO.findForUpdateByScheduleMonth(LocalDate.of(2026, 9, 1))).thenReturn(Optional.empty());
        givenDriver(1L, "王小明", true);
        givenShift(1L, ShiftType.WORK, null);
        givenRoute(10L, "TN-2001", 1L, 5, OrderStatus.CONFIRMED);

        assertTrue(publishFailure().contains("2026-09 的班表尚未發布"));
    }

    @Test
    void 沒司機_休假_超載_一次列出() {
        givenDriver(2L, "李大華", true);
        givenDriver(3L, "陳阿明", true);
        givenShift(2L, ShiftType.DAY_OFF, null);
        givenShift(3L, ShiftType.WORK, null);
        givenRoute(10L, "TN-2001", null, 5, OrderStatus.CONFIRMED);
        givenRoute(11L, "TN-2002", 2L, 5, OrderStatus.CONFIRMED);
        givenRoute(12L, "TN-2003", 3L, 12, OrderStatus.CONFIRMED);

        String message = publishFailure();

        assertTrue(message.contains("TN-2001 尚未指派司機"), message);
        assertTrue(message.contains("TN-2002（李大華）：當天休假"), message);
        assertTrue(message.contains("車輛 TN-2003 裝載 12 箱，超過容量 10 箱"), message);
    }

    @Test
    void 已發布或沒有有效訂單的路線_不檢查() {
        givenDriver(1L, "王小明", true);
        givenDriver(2L, "李大華", true);
        givenDriver(3L, "陳阿明", true);
        givenShift(1L, ShiftType.DAY_OFF, null);
        givenShift(2L, ShiftType.DAY_OFF, null);
        givenShift(3L, ShiftType.WORK, null);
        givenRoute(10L, "TN-2001", 1L, 5, OrderStatus.CONFIRMED).setStatus(RouteStatus.PUBLISHED);
        givenRoute(11L, "TN-2002", 2L, 5, OrderStatus.COMPLETED);
        givenRoute(12L, "TN-2003", 3L, 5, OrderStatus.CONFIRMED);

        assertDoesNotThrow(() -> guard.assertCanPublish(DATE));
    }

    @Test
    void 撤回後_配送中的貨物仍不能用一般排車改派() {
        RoutesEntity route = givenRoute(10L, "TN-2001", 1L, 5, OrderStatus.IN_DELIVERY);
        when(routesDAO.findByDateAndWarehouseIdForUpdate(DATE, 1L)).thenReturn(List.of(route));
        OrdersEntity delivering = new OrdersEntity();
        delivering.setOrderNumber("DO-001");
        delivering.setStatus(OrderStatus.IN_DELIVERY);
        when(ordersDAO.findByRouteIdIn(List.of(10L))).thenReturn(List.of(delivering));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> guard.assertCanReplan(DATE, 1L));
        assertTrue(e.getMessage().contains("DO-001"), e.getMessage());
    }

    @Test
    void 撤回後_已點交的貨物仍不能用一般排車改派() {
        RoutesEntity route = givenRoute(10L, "TN-2001", 1L, 5, OrderStatus.LOADED);
        when(routesDAO.findByDateAndWarehouseIdForUpdate(DATE, 1L)).thenReturn(List.of(route));
        OrdersEntity loaded = new OrdersEntity();
        loaded.setOrderNumber("DO-002");
        loaded.setStatus(OrderStatus.LOADED);
        when(ordersDAO.findByRouteIdIn(List.of(10L))).thenReturn(List.of(loaded));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> guard.assertCanReplan(DATE, 1L));
        assertTrue(e.getMessage().contains("DO-002"), e.getMessage());
    }

    @Test
    void 撤回後_尚未回倉的車輛仍不能重排() {
        RoutesEntity route = givenRoute(10L, "TN-2001", 1L, 5, OrderStatus.CONFIRMED);
        when(routesDAO.findByDateAndWarehouseIdForUpdate(DATE, 1L)).thenReturn(List.of(route));
        OrdersEntity waiting = new OrdersEntity();
        waiting.setStatus(OrderStatus.CONFIRMED);
        when(ordersDAO.findByRouteIdIn(List.of(10L))).thenReturn(List.of(waiting));
        when(routesDAO.hasOpenMileage(List.of(10L))).thenReturn(true);
        assertThrows(IllegalArgumentException.class, () -> guard.assertCanReplan(DATE, 1L));
        when(routesDAO.hasOpenMileage(List.of(10L))).thenReturn(false);
        assertDoesNotThrow(() -> guard.assertCanReplan(DATE, 1L));
    }

    private String publishFailure() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> guard.assertCanPublish(date));
        return e.getMessage();
    }

    private void givenPublishDate(LocalDate date) {
        this.date = date;
        when(routesDAO.findByDateForUpdate(date)).thenReturn(routes);
        when(driverShiftsDAO.findAllByWorkDate(date)).thenReturn(shifts);
        givenMonth(ScheduleStatus.PUBLISHED);
    }

    private void givenMonth(ScheduleStatus status) {
        ScheduleMonthsEntity month = new ScheduleMonthsEntity();
        month.setStatus(status);
        when(scheduleMonthsDAO.findForUpdateByScheduleMonth(date.withDayOfMonth(1))).thenReturn(Optional.of(month));
    }

    private void givenDriver(Long id, String name, boolean active) {
        DriversEntity driver = new DriversEntity();
        driver.setId(id);
        driver.setName(name);
        driver.setIsActive(active);
        drivers.add(driver);
    }

    private void givenShift(Long driverId, ShiftType type, String reason) {
        DriverShiftsEntity shift = new DriverShiftsEntity();
        shift.setDriverId(driverId);
        shift.setWorkDate(date);
        shift.setShiftType(type);
        shift.setChangeReason(reason);
        shifts.add(shift);
    }

    /** 草稿路線，車輛容量 10 箱，車輛 id 用路線 id + 100 */
    private RoutesEntity givenRoute(Long routeId, String plate, Long driverId, int boxes, OrderStatus orderStatus) {
        RoutesEntity route = new RoutesEntity();
        route.setId(routeId);
        route.setDate(date);
        route.setVehicleId(routeId + 100);
        route.setDriverId(driverId);
        route.setStatus(RouteStatus.DRAFT);
        routes.add(route);

        OrdersEntity order = new OrdersEntity();
        order.setRouteId(routeId);
        order.setStatus(orderStatus);
        order.setBoxCount(boxes);
        when(ordersDAO.findByRouteIdOrderBySequence(routeId)).thenReturn(List.of(order));

        VehiclesEntity vehicle = new VehiclesEntity();
        vehicle.setId(routeId + 100);
        vehicle.setPlateNumber(plate);
        vehicle.setCapacity(10);
        when(vehiclesDAO.findById(routeId + 100)).thenReturn(Optional.of(vehicle));
        return route;
    }
}
