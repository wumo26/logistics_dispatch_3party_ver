package com.example.backend.dto.respones;

import com.example.backend.constants.ShiftType;

/** 調度看板使用的已發布班次；只在查今天時回傳上班打卡狀態。 */
public record DispatchDriverShiftResponse(Long driverId, ShiftType shiftType, Boolean clockedIn) {}
