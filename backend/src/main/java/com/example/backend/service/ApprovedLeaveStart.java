package com.example.backend.service;

import com.example.backend.entity.DriverLeaveRequestsEntity;

import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.List;

final class ApprovedLeaveStart {
    private ApprovedLeaveStart() {}

    record Adjustment(LocalDateTime expectedStart, Long coveringRequestId) {}

    static Adjustment adjust(LocalDateTime scheduledStart, List<DriverLeaveRequestsEntity> approvedLeaves) {
        if (scheduledStart == null) return new Adjustment(null, null);
        LocalDateTime expectedStart = scheduledStart;
        Long coveringRequestId = null;
        for (var leave : approvedLeaves.stream()
                .filter(item -> !Boolean.TRUE.equals(item.getFullDay())
                        && item.getLeaveStart() != null && item.getLeaveEnd() != null)
                .sorted(Comparator.comparing(DriverLeaveRequestsEntity::getLeaveStart)).toList()) {
            LocalDateTime from = scheduledStart.toLocalDate().atTime(leave.getLeaveStart());
            LocalDateTime to = scheduledStart.toLocalDate().atTime(leave.getLeaveEnd());
            if (!to.isAfter(from)) to = to.plusDays(1);
            if (!from.isAfter(expectedStart) && to.isAfter(expectedStart)) {
                expectedStart = to;
                coveringRequestId = leave.getId();
            }
        }
        return new Adjustment(expectedStart, coveringRequestId);
    }
}
