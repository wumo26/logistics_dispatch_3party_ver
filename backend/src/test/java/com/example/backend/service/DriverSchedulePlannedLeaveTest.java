package com.example.backend.service;

import com.example.backend.constants.LeaveRequestStatus;
import com.example.backend.constants.ScheduleStatus;
import com.example.backend.constants.ShiftType;
import com.example.backend.dao.AttendanceRecordsDAO;
import com.example.backend.dao.DriverLeaveRequestsDAO;
import com.example.backend.dao.DriverShiftsDAO;
import com.example.backend.dao.DriversDAO;
import com.example.backend.dao.RoutesDAO;
import com.example.backend.dao.ScheduleMonthsDAO;
import com.example.backend.dto.request.DriverShiftDTO;
import com.example.backend.entity.DriverLeaveRequestsEntity;
import com.example.backend.entity.DriverShiftsEntity;
import com.example.backend.entity.DriversEntity;
import com.example.backend.entity.ScheduleMonthsEntity;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DriverSchedulePlannedLeaveTest {
    private static final YearMonth FUTURE_MONTH = YearMonth.now(ZoneId.of("Asia/Taipei")).plusMonths(2);
    private static final LocalTime START = LocalTime.of(8, 0);
    private static final LocalTime END = LocalTime.of(17, 0);
    private final ScheduleMonthsDAO months = mock(ScheduleMonthsDAO.class);
    private final DriverShiftsDAO shifts = mock(DriverShiftsDAO.class);
    private final DriversDAO drivers = mock(DriversDAO.class);
    private final DriverLeaveRequestsDAO leaves = mock(DriverLeaveRequestsDAO.class);
    private final DriverScheduleService service = new DriverScheduleService(
            months, shifts, drivers, mock(AttendanceRecordsDAO.class), leaves, mock(RoutesDAO.class));

    @Test
    void 建班表會連結部分假與整天假但只把整天假改為請假班別() {
        LocalDate first = FUTURE_MONTH.atDay(1);
        DriverLeaveRequestsEntity partial = approvedLeave(first, false);
        DriverLeaveRequestsEntity full = approvedLeave(first.plusDays(1), true);
        DriversEntity driver = driver();
        when(drivers.findActiveForScheduleUpdate()).thenReturn(List.of(driver));
        when(leaves.findUnlinkedPlannedLeavesForUpdate(List.of(1L), first, FUTURE_MONTH.atEndOfMonth()))
                .thenReturn(List.of(partial, full));
        when(months.save(any())).thenAnswer(invocation -> {
            ScheduleMonthsEntity month = invocation.getArgument(0);
            month.setId(20L);
            return month;
        });
        when(shifts.saveAll(any())).thenAnswer(invocation -> {
            List<DriverShiftsEntity> generated = invocation.getArgument(0);
            for (int i = 0; i < generated.size(); i++) generated.get(i).setId(100L + i);
            assertEquals(ShiftType.UNASSIGNED, generated.get(0).getShiftType());
            assertEquals(START, generated.get(0).getWorkStart());
            assertEquals(ShiftType.LEAVE, generated.get(1).getShiftType());
            return generated;
        });

        service.generateMonth(FUTURE_MONTH);

        assertEquals(100L, partial.getDriverShiftId());
        assertEquals(101L, full.getDriverShiftId());
        assertEquals(LocalTime.of(10, 0), partial.getLeaveEnd());
    }

    @Test
    void 核准部分假約束修訂草稿而重新發布前保留已發布上班時間() {
        LocalDate date = FUTURE_MONTH.atDay(1);
        ScheduleMonthsEntity month = new ScheduleMonthsEntity();
        month.setId(20L);
        month.setScheduleMonth(date);
        month.setStatus(ScheduleStatus.PUBLISHED);
        month.setRevisionOpen(true);
        DriverShiftsEntity shift = new DriverShiftsEntity();
        shift.setId(100L);
        shift.setScheduleMonthId(20L);
        shift.setDriverId(1L);
        shift.setWorkDate(date);
        shift.setAssignment(new DriverShiftsEntity.Assignment(ShiftType.WORK, START, END, null), false);
        DriverLeaveRequestsEntity partial = approvedLeave(date, false);
        partial.setDriverShiftId(100L);
        when(months.findForUpdate(20L)).thenReturn(Optional.of(month));
        when(months.save(any())).thenAnswer(invocation -> invocation.getArgument(0));
        when(shifts.findById(100L)).thenReturn(Optional.of(shift));
        when(shifts.findAllByScheduleMonthIdOrderByWorkDateAscDriverIdAsc(20L)).thenReturn(List.of(shift));
        when(shifts.saveAndFlush(any())).thenAnswer(invocation -> invocation.getArgument(0));
        when(drivers.findById(1L)).thenReturn(Optional.of(driver()));
        when(leaves.findApprovedPlannedPartials(List.of(100L))).thenReturn(List.of(partial));

        DriverShiftDTO update = new DriverShiftDTO();
        update.setShiftType(ShiftType.WORK);
        update.setWorkStart(LocalTime.of(9, 30));
        update.setWorkEnd(END);
        assertThrows(IllegalArgumentException.class, () -> service.updateShift(100L, update));
        assertEquals(START, shift.getWorkStart());

        // 已開啟的修訂可能在核准部分假以前就存了不相容的時間，發布時仍須擋下。
        shift.setAssignment(new DriverShiftsEntity.Assignment(ShiftType.WORK, update.getWorkStart(), END, null), true);
        assertThrows(IllegalArgumentException.class, () -> service.publish(20L));
        assertTrue(month.isRevisionOpen());
        assertEquals(START, shift.getWorkStart());

        update.setWorkStart(LocalTime.of(9, 0));
        service.updateShift(100L, update);
        assertEquals(START, shift.getWorkStart());
        service.publish(20L);
        assertEquals(LocalTime.of(9, 0), shift.getWorkStart());
        assertEquals(ShiftType.WORK, shift.getShiftType());
    }

    private DriversEntity driver() {
        DriversEntity driver = new DriversEntity();
        driver.setId(1L);
        driver.setWorkStart(START);
        driver.setWorkEnd(END);
        return driver;
    }

    private DriverLeaveRequestsEntity approvedLeave(LocalDate date, boolean fullDay) {
        DriverLeaveRequestsEntity request = new DriverLeaveRequestsEntity();
        request.setDriverId(1L);
        request.setWorkDate(date);
        request.setFullDay(fullDay);
        request.setStatus(LeaveRequestStatus.APPROVED);
        if (!fullDay) {
            request.setLeaveStart(LocalTime.of(9, 0));
            request.setLeaveEnd(LocalTime.of(10, 0));
        }
        return request;
    }
}
