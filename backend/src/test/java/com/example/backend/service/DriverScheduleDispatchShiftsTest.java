package com.example.backend.service;

import com.example.backend.constants.ScheduleStatus;
import com.example.backend.constants.ShiftType;
import com.example.backend.dao.AttendanceRecordsDAO;
import com.example.backend.dao.DriverLeaveRequestsDAO;
import com.example.backend.dao.DriverShiftsDAO;
import com.example.backend.dao.DriversDAO;
import com.example.backend.dao.RoutesDAO;
import com.example.backend.dao.ScheduleMonthsDAO;
import com.example.backend.entity.DriverShiftsEntity;
import com.example.backend.entity.ScheduleMonthsEntity;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class DriverScheduleDispatchShiftsTest {
    private final ScheduleMonthsDAO months = mock(ScheduleMonthsDAO.class);
    private final DriverShiftsDAO shifts = mock(DriverShiftsDAO.class);
    private final AttendanceRecordsDAO attendance = mock(AttendanceRecordsDAO.class);
    private final DriverScheduleService service = new DriverScheduleService(months, shifts, mock(DriversDAO.class),
            attendance, mock(DriverLeaveRequestsDAO.class), mock(RoutesDAO.class));

    @Test
    void todayReturnsActualClockInStatus() {
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Taipei"));
        publishedMonth(today);
        when(shifts.findAllByWorkDate(today)).thenReturn(List.of(workingShift(1L), workingShift(2L)));
        when(attendance.findClockedInDriverIds(today)).thenReturn(List.of(1L));

        var result = service.findDispatchShifts(today);

        assertEquals(List.of(true, false), result.stream().map(row -> row.clockedIn()).toList());
    }

    @Test
    void futureUsesThePublishedShiftWhileARevisionIsOpen() {
        LocalDate tomorrow = LocalDate.now(ZoneId.of("Asia/Taipei")).plusDays(1);
        publishedMonth(tomorrow).setRevisionOpen(true);
        DriverShiftsEntity published = workingShift(1L);
        published.setAssignment(new DriverShiftsEntity.Assignment(ShiftType.LEAVE, null, null, "修訂草稿"), true);
        DriverShiftsEntity draft = workingShift(2L);
        draft.setDraftOnly(true);
        when(shifts.findAllByWorkDate(tomorrow)).thenReturn(List.of(published, draft));

        var result = service.findDispatchShifts(tomorrow);

        assertEquals(1, result.size());
        assertEquals(ShiftType.WORK, result.getFirst().shiftType());
        assertNull(result.getFirst().clockedIn());
        verifyNoInteractions(attendance);
    }

    private ScheduleMonthsEntity publishedMonth(LocalDate date) {
        ScheduleMonthsEntity month = new ScheduleMonthsEntity();
        month.setStatus(ScheduleStatus.PUBLISHED);
        when(months.findByScheduleMonth(date.withDayOfMonth(1))).thenReturn(Optional.of(month));
        return month;
    }

    private DriverShiftsEntity workingShift(long driverId) {
        DriverShiftsEntity shift = new DriverShiftsEntity();
        shift.setDriverId(driverId);
        shift.setShiftType(ShiftType.WORK);
        return shift;
    }
}
