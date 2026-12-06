package com.example.backend.service;

import com.example.backend.constants.LeaveRequestMode;
import com.example.backend.constants.LeaveRequestStatus;
import com.example.backend.constants.RouteStatus;
import com.example.backend.constants.ScheduleStatus;
import com.example.backend.constants.ShiftType;
import com.example.backend.dao.AttendanceRecordsDAO;
import com.example.backend.dao.DriverLeaveRequestsDAO;
import com.example.backend.dao.DriverShiftsDAO;
import com.example.backend.dao.DriversDAO;
import com.example.backend.dao.RoutesDAO;
import com.example.backend.dao.ScheduleMonthsDAO;
import com.example.backend.dto.request.DriverShiftDTO;
import com.example.backend.dto.request.ScheduleMonthDTO;
import com.example.backend.dto.respones.DispatchDriverShiftResponse;
import com.example.backend.entity.DriverLeaveRequestsEntity;
import com.example.backend.entity.DriverShiftsEntity;
import com.example.backend.entity.DriverShiftsEntity.Assignment;
import com.example.backend.entity.DriversEntity;
import com.example.backend.entity.ScheduleMonthsEntity;
import jakarta.persistence.EntityNotFoundException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.*;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

@Service
@Transactional
public class DriverScheduleService {

    private static final ZoneId TAIPEI = ZoneId.of("Asia/Taipei");

    private final ScheduleMonthsDAO scheduleMonthsDAO;
    private final DriverShiftsDAO driverShiftsDAO;
    private final DriversDAO driversDAO;
    private final AttendanceRecordsDAO attendanceRecordsDAO;
    private final DriverLeaveRequestsDAO leaveRequestsDAO;
    private final RoutesDAO routesDAO;

    public DriverScheduleService(
            ScheduleMonthsDAO scheduleMonthsDAO,
            DriverShiftsDAO driverShiftsDAO,
            DriversDAO driversDAO,
            AttendanceRecordsDAO attendanceRecordsDAO,
            DriverLeaveRequestsDAO leaveRequestsDAO,
            RoutesDAO routesDAO
    ) {
        this.scheduleMonthsDAO = scheduleMonthsDAO;
        this.driverShiftsDAO = driverShiftsDAO;
        this.driversDAO = driversDAO;
        this.attendanceRecordsDAO = attendanceRecordsDAO;
        this.leaveRequestsDAO = leaveRequestsDAO;
        this.routesDAO = routesDAO;
    }

    /**
     * 每個月底自動建立下下個月班表，例如 7 月底建立 9 月班表。
     * generateMonth 是冪等操作，同一月份重複觸發不會建立第二份班表。
     */
    @Scheduled(cron = "0 0 1 L * *", zone = "Asia/Taipei")
    public void generatePlanningScheduleAtMonthEnd() {
        generateMonth(YearMonth.now(TAIPEI).plusMonths(2));
    }

    public ScheduleMonthDTO generateMonth(YearMonth targetMonth) {
        if (targetMonth == null) {
            throw new IllegalArgumentException("班表月份不能為空");
        }

        LocalDate firstDay = targetMonth.atDay(1);
        // 先鎖司機再讀取班表，讓同時建表和核准預排假的交易依序處理。
        List<DriversEntity> activeDrivers = driversDAO.findActiveForScheduleUpdate();
        return scheduleMonthsDAO.findByScheduleMonth(firstDay)
                .map(this::toMonthDTO)
                .orElseGet(() -> createMonth(targetMonth, activeDrivers));
    }

    @Transactional(readOnly = true)
    public ScheduleMonthDTO findMonth(YearMonth targetMonth) {
        if (targetMonth == null) {
            throw new IllegalArgumentException("班表月份不能為空");
        }
        return toMonthDTO(scheduleMonthsDAO.findByScheduleMonth(targetMonth.atDay(1))
                .orElseThrow(() -> new EntityNotFoundException("找不到 " + targetMonth + " 的班表")));
    }

    @Transactional(readOnly = true)
    public List<DriverShiftDTO> findMonthShifts(Long scheduleMonthId) {
        ScheduleMonthsEntity month = findMonthEntity(scheduleMonthId);
        LocalDate editableFrom = firstEditableDate(month);
        return driverShiftsDAO.findAllByScheduleMonthIdOrderByWorkDateAscDriverIdAsc(scheduleMonthId)
                .stream()
                .filter(shift -> !shift.isDraftOnly() || (month.isRevisionOpen()
                        && !shift.getWorkDate().isBefore(editableFrom)))
                .map(shift -> toShiftDTO(shift, month.isRevisionOpen()
                        && !shift.getWorkDate().isBefore(editableFrom)))
                .toList();
    }

    @Transactional(readOnly = true)
    public List<DispatchDriverShiftResponse> findDispatchShifts(LocalDate date) {
        ScheduleMonthsEntity month = scheduleMonthsDAO.findByScheduleMonth(date.withDayOfMonth(1))
                .orElseThrow(() -> new EntityNotFoundException("找不到當月班表"));
        if (month.getStatus() != ScheduleStatus.PUBLISHED) {
            throw new IllegalArgumentException("當月班表尚未發布");
        }

        boolean today = date.equals(LocalDate.now(TAIPEI));
        Set<Long> clockedIn = today ? new HashSet<>(attendanceRecordsDAO.findClockedInDriverIds(date)) : Set.of();
        return driverShiftsDAO.findAllByWorkDate(date).stream()
                .filter(shift -> !shift.isDraftOnly())
                .map(shift -> new DispatchDriverShiftResponse(shift.getDriverId(), shift.getShiftType(),
                        today ? clockedIn.contains(shift.getDriverId()) : null))
                .toList();
    }

    /** 主管編輯草稿中的單日班次。 */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public DriverShiftDTO updateShift(Long shiftId, DriverShiftDTO dto) {
        if (dto == null) {
            throw new IllegalArgumentException("班次資料不能為空");
        }
        if (dto.requestedLegacyOvertimeMinutes() != null
                && dto.requestedLegacyOvertimeMinutes() != 0) {
            throw new IllegalArgumentException("已取消預排加班；加班改依實際下班打卡時間每滿 30 分鐘計算");
        }

        DriverShiftsEntity shift = findShiftEntity(shiftId);
        requireCurrentVersion(shift, dto.getVersion());
        ScheduleMonthsEntity month = findMonthForUpdate(shift.getScheduleMonthId());
        ensureDraft(month);
        if (shift.getWorkDate().isBefore(firstEditableDate(month))) {
            throw new IllegalArgumentException("修訂草稿只能編輯明天起的班次");
        }

        ShiftType shiftType = dto.getShiftType();
        if (shiftType == null) {
            throw new IllegalArgumentException("請選擇上班、休假、請假或尚未安排");
        }
        if (shift.assignment(month.isRevisionOpen()).type() == ShiftType.LEAVE && shiftType != ShiftType.LEAVE
                && leaveRequestsDAO.existsByDriverShiftIdAndRequestModeAndStatus(
                        shiftId, LeaveRequestMode.PREPLANNED, LeaveRequestStatus.APPROVED)) {
            throw new IllegalArgumentException("此班次已有核准的預排請假，不能直接改成其他班別");
        }

        DriversEntity driver = driversDAO.findById(shift.getDriverId())
                .orElseThrow(() -> new EntityNotFoundException("找不到司機，ID：" + shift.getDriverId()));

        Assignment assignment = switch (shiftType) {
            case WORK -> workingAssignment(dto);
            case DAY_OFF -> new Assignment(shiftType, null, null, normalizeReason(dto.getChangeReason(), "主管排定休假"));
            case LEAVE -> new Assignment(shiftType, null, null, requireReason(dto.getChangeReason()));
            case UNASSIGNED -> new Assignment(shiftType, driver.getWorkStart(), driver.getWorkEnd(), "尚未安排");
        };
        validateApprovedPlannedPartials(assignment, leaveRequestsDAO.findApprovedPlannedPartials(List.of(shiftId)));
        shift.setAssignment(assignment, month.isRevisionOpen());
        return toShiftDTO(driverShiftsDAO.saveAndFlush(shift), month.isRevisionOpen());
    }

    /** 一鍵排班必須整批成功；任一班次驗證失敗時回滾全部修改。 */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public List<DriverShiftDTO> updateShiftsBatch(Long scheduleMonthId, List<DriverShiftDTO> updates) {
        ScheduleMonthsEntity month = findMonthForUpdate(scheduleMonthId);
        boolean published = month.getStatus() == ScheduleStatus.PUBLISHED && !month.isRevisionOpen();
        if (!published) ensureDraft(month);
        if (updates == null || updates.isEmpty()) {
            throw new IllegalArgumentException("批次排班不能為空");
        }
        Set<Long> seenIds = new HashSet<>();
        LocalDate today = LocalDate.now(TAIPEI);
        for (DriverShiftDTO update : updates) {
            if (update == null || update.getId() == null || !seenIds.add(update.getId())) {
                throw new IllegalArgumentException("批次排班包含空白或重複的班次 ID");
            }
            DriverShiftsEntity shift = findShiftEntity(update.getId());
            if (!scheduleMonthId.equals(shift.getScheduleMonthId())) {
                throw new IllegalArgumentException("批次排班包含其他月份的班次");
            }
            if (published && (update.getShiftType() != ShiftType.LEAVE
                    || !shift.getWorkDate().isAfter(today))) {
                throw new IllegalArgumentException("已發布班表只可批次將未來的上班班次設為請假");
            }
        }
        if (published) {
            return updates.stream()
                    .map(update -> markLeave(update.getId(), update.getChangeReason(), update.getVersion())).toList();
        }
        return updates.stream().map(update -> updateShift(update.getId(), update)).toList();
    }

    /**
     * 班表草稿建立後若新增司機，主管可呼叫此方法補齊該司機整月班次。
     * 已發布班表不自動插入新司機，避免司機看到未經主管確認的班次。
     */
    public List<DriverShiftDTO> syncActiveDrivers(Long scheduleMonthId) {
        List<DriversEntity> activeDrivers = driversDAO.findActiveForScheduleUpdate();
        ScheduleMonthsEntity month = findMonthForUpdate(scheduleMonthId);
        ensureDraft(month);
        YearMonth targetMonth = YearMonth.from(month.getScheduleMonth());
        LocalDate firstDay = firstEditableDate(month);
        LocalDate lastDay = targetMonth.atEndOfMonth();
        if (firstDay.isAfter(lastDay)) {
            return findMonthShifts(scheduleMonthId);
        }

        List<DriverShiftsEntity> newShifts = activeDrivers.stream()
                .flatMap(driver -> {
                    Set<LocalDate> existingDates = new HashSet<>();
                    driverShiftsDAO.findAllByDriverIdAndWorkDateBetweenOrderByWorkDateAsc(
                            driver.getId(), firstDay, lastDay)
                            .forEach(shift -> existingDates.add(shift.getWorkDate()));
                    return firstDay.datesUntil(lastDay.plusDays(1))
                            .filter(date -> !existingDates.contains(date))
                            .map(date -> newUnassignedShift(scheduleMonthId, driver, date, month.isRevisionOpen()));
                }).toList();
        saveNewShifts(newShifts, firstDay, lastDay);
        return findMonthShifts(scheduleMonthId);
    }

    /** 新司機核准後，自生效日起補入所有已存在月份的班表。 */
    public void synchronizeDriverAvailability(DriversEntity driver, LocalDate effectiveFrom) {
        if (driver == null || driver.getId() == null || effectiveFrom == null
                || !Boolean.TRUE.equals(driver.getIsActive())) {
            return;
        }

        driversDAO.findForScheduleUpdate(driver.getId()).orElseThrow();
        for (ScheduleMonthsEntity month : scheduleMonthsDAO.findAll()) {
            LocalDate monthStart = month.getScheduleMonth();
            LocalDate monthEnd = YearMonth.from(monthStart).atEndOfMonth();
            if (monthEnd.isBefore(effectiveFrom)) {
                continue;
            }

            addMissingDriverShifts(month, driver, latest(firstEditableDate(month), effectiveFrom));
        }
    }

    /** 主管從班表調整請假時，修訂中的變更等到重新發布才生效。 */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public DriverShiftDTO markLeaveFromSchedule(Long shiftId, String reason, Long version) {
        DriverShiftsEntity shift = findShiftEntity(shiftId);
        ScheduleMonthsEntity month = findMonthForUpdate(shift.getScheduleMonthId());
        if (month.isRevisionOpen()) {
            DriverShiftDTO update = new DriverShiftDTO();
            update.setVersion(version);
            update.setShiftType(ShiftType.LEAVE);
            update.setChangeReason(reason);
            return updateShift(shiftId, update);
        }
        return markLeave(shiftId, reason, version);
    }

    /**
     * 主管將今天或未來的班次改為請假；草稿及已發布班表都可使用。
     * 若司機已打過上班卡，應保留原班次並以實際下班時間記錄提早離開。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public DriverShiftDTO markLeave(Long shiftId, String reason, Long version) {
        DriverShiftsEntity shift = findShiftEntity(shiftId);
        requireCurrentVersion(shift, version);
        ScheduleMonthsEntity month = findMonthForUpdate(shift.getScheduleMonthId());

        if (shift.getWorkDate().isBefore(LocalDate.now(TAIPEI))) {
            throw new IllegalArgumentException("不能把過去的班次改為請假");
        }
        if (attendanceRecordsDAO.existsByDriverShiftId(shiftId)) {
            throw new IllegalArgumentException("司機已打過上班卡，請保留班次並記錄實際下班時間");
        }
        if (month.getStatus() == ScheduleStatus.PUBLISHED && !shift.isDraftOnly()
                && shift.getShiftType() != ShiftType.WORK) {
            throw new IllegalArgumentException("已發布班表只能將上班班次改為請假");
        }
        Assignment leave = new Assignment(ShiftType.LEAVE, null, null, requireReason(reason));
        validateApprovedPlannedPartials(leave, leaveRequestsDAO.findApprovedPlannedPartials(List.of(shiftId)));
        shift.setAssignment(leave, shift.isDraftOnly());
        if (month.isRevisionOpen() && shift.getDraftShiftType() != null) {
            shift.setAssignment(leave, true);
        }
        return toShiftDTO(driverShiftsDAO.saveAndFlush(shift), shift.isDraftOnly());
    }

    public ScheduleMonthDTO withdraw(Long scheduleMonthId) {
        ScheduleMonthsEntity month = findMonthForUpdate(scheduleMonthId);
        if (month.getStatus() != ScheduleStatus.PUBLISHED || month.isRevisionOpen()) {
            throw new IllegalArgumentException("只有已發布的班表可以撤回");
        }
        LocalDate today = LocalDate.now(TAIPEI);
        if (!YearMonth.from(month.getScheduleMonth()).atEndOfMonth().isAfter(today)) {
            throw new IllegalArgumentException("這個月已沒有可調整的未來班次");
        }
        month.setRevisionOpen(true);
        return toMonthDTO(scheduleMonthsDAO.save(month));
    }

    /** 發布前要求每一位司機每天都已被標示為上班或休假。 */
    public ScheduleMonthDTO publish(Long scheduleMonthId) {
        ScheduleMonthsEntity month = findMonthForUpdate(scheduleMonthId);
        ensureDraft(month);

        List<DriverShiftsEntity> shifts =
                driverShiftsDAO.findAllByScheduleMonthIdOrderByWorkDateAscDriverIdAsc(scheduleMonthId);
        if (shifts.isEmpty()) {
            throw new IllegalArgumentException("班表內沒有司機班次，無法發布");
        }

        LocalDate firstDay = firstEditableDate(month);
        LocalDate lastDay = YearMonth.from(month.getScheduleMonth()).atEndOfMonth();
        boolean revise = month.isRevisionOpen();
        DriverShiftsEntity unassigned = shifts.stream()
                .filter(shift -> !shift.getWorkDate().isBefore(firstDay))
                .filter(shift -> shift.assignment(revise).type() == ShiftType.UNASSIGNED)
                .findFirst()
                .orElse(null);
        if (unassigned != null) {
            throw new IllegalArgumentException(
                    "班表尚未排完：司機 ID " + unassigned.getDriverId()
                            + " 在 " + unassigned.getWorkDate() + " 尚未安排"
            );
        }

        List<DriverShiftsEntity> editableShifts = shifts.stream()
                .filter(shift -> !shift.getWorkDate().isBefore(firstDay)).toList();
        if (!editableShifts.isEmpty()) {
            Map<Long, List<DriverLeaveRequestsEntity>> partialsByShift = leaveRequestsDAO.findApprovedPlannedPartials(
                            editableShifts.stream().map(DriverShiftsEntity::getId).toList()).stream()
                    .collect(Collectors.groupingBy(DriverLeaveRequestsEntity::getDriverShiftId));
            editableShifts.forEach(shift -> validateApprovedPlannedPartials(
                    shift.assignment(revise), partialsByShift.getOrDefault(shift.getId(), List.of())));
        }

        Map<DriverWorkDate, ShiftType> scheduledDays = new HashMap<>();
        editableShifts.forEach(shift -> scheduledDays.put(new DriverWorkDate(shift.getDriverId(), shift.getWorkDate()),
                shift.assignment(revise).type()));
        for (DriversEntity driver : driversDAO.findAllByIsActiveTrueOrderByIdAsc()) {
            for (LocalDate date = firstDay; !date.isAfter(lastDay);
                 date = date.plusDays(1)) {
                if (!scheduledDays.containsKey(new DriverWorkDate(driver.getId(), date))) {
                    throw new IllegalArgumentException("班表缺少司機 " + driver.getName()
                            + " 在 " + date + " 的班次，請先同步新司機");
                }
            }
        }

        if (revise && !firstDay.isAfter(lastDay)) {
            for (var route : routesDAO.findByDateBetween(firstDay, lastDay)) {
                if (route.getStatus() == RouteStatus.PUBLISHED
                        && scheduledDays.get(new DriverWorkDate(route.getDriverId(), route.getDate())) != ShiftType.WORK) {
                    throw new IllegalArgumentException(route.getDate()
                            + " 已發布的路線仍指派給未排上班的司機，請先到調度看板撤回並調整該路線");
                }
            }
        }
        if (revise) {
            shifts.stream().filter(shift -> shift.getDraftShiftType() != null || shift.isDraftOnly())
                    .forEach(shift -> shift.finishRevision(!shift.getWorkDate().isBefore(firstDay)));
        }
        month.setStatus(ScheduleStatus.PUBLISHED);
        month.setRevisionOpen(false);
        month.setPublishedAt(LocalDateTime.now(TAIPEI));
        return toMonthDTO(scheduleMonthsDAO.save(month));
    }

    /** 司機端只能讀取已發布的班表。 */
    @Transactional(readOnly = true)
    public List<DriverShiftDTO> findPublishedForDriver(Long driverId, LocalDate from, LocalDate to) {
        validateDateRange(from, to);
        if (!driversDAO.existsById(driverId)) {
            throw new EntityNotFoundException("找不到司機，ID：" + driverId);
        }

        Map<Long, ScheduleMonthsEntity> months = new HashMap<>();
        return driverShiftsDAO.findAllByDriverIdAndWorkDateBetweenOrderByWorkDateAsc(driverId, from, to)
                .stream()
                .filter(shift -> !shift.isDraftOnly())
                .filter(shift -> months.computeIfAbsent(
                        shift.getScheduleMonthId(),
                        this::findMonthEntity
                ).getStatus() == ScheduleStatus.PUBLISHED)
                .map(this::toShiftDTO)
                .toList();
    }

    private ScheduleMonthDTO createMonth(YearMonth targetMonth, List<DriversEntity> activeDrivers) {
        LocalDateTime now = LocalDateTime.now(TAIPEI);
        ScheduleMonthsEntity month = new ScheduleMonthsEntity();
        month.setScheduleMonth(targetMonth.atDay(1));
        month.setStatus(ScheduleStatus.DRAFT);
        month.setGeneratedAt(now);
        month = scheduleMonthsDAO.save(month);

        Long monthId = month.getId();
        List<DriverShiftsEntity> shifts = activeDrivers.stream()
                .flatMap(driver -> targetMonth.atDay(1).datesUntil(targetMonth.atEndOfMonth().plusDays(1))
                        .map(date -> newUnassignedShift(monthId, driver, date, false)))
                .toList();
        saveNewShifts(shifts, targetMonth.atDay(1), targetMonth.atEndOfMonth());

        return toMonthDTO(month);
    }

    private record DriverWorkDate(Long driverId, LocalDate date) {}

    private void saveNewShifts(List<DriverShiftsEntity> shifts, LocalDate firstDay, LocalDate lastDay) {
        if (shifts.isEmpty()) {
            return;
        }
        List<Long> driverIds = shifts.stream().map(DriverShiftsEntity::getDriverId).distinct().toList();
        var requests = leaveRequestsDAO.findUnlinkedPlannedLeavesForUpdate(driverIds, firstDay, lastDay);
        Map<DriverWorkDate, DriverShiftsEntity> shiftsByDate = new HashMap<>();
        shifts.forEach(shift -> shiftsByDate.put(new DriverWorkDate(shift.getDriverId(), shift.getWorkDate()), shift));
        for (DriverLeaveRequestsEntity request : requests) {
            DriverShiftsEntity shift = shiftsByDate.get(new DriverWorkDate(request.getDriverId(), request.getWorkDate()));
            if (shift != null && Boolean.TRUE.equals(request.getFullDay())
                    && request.getStatus() == LeaveRequestStatus.APPROVED) {
                shift.setAssignment(new Assignment(ShiftType.LEAVE, null, null, plannedLeaveReason(request)),
                        shift.isDraftOnly());
            }
        }
        driverShiftsDAO.saveAll(shifts);
        for (DriverLeaveRequestsEntity request : requests) {
            DriverShiftsEntity shift = shiftsByDate.get(new DriverWorkDate(request.getDriverId(), request.getWorkDate()));
            if (shift != null) {
                request.setDriverShiftId(shift.getId());
            }
        }
    }

    private void validateApprovedPlannedPartials(Assignment assignment, List<DriverLeaveRequestsEntity> requests) {
        for (DriverLeaveRequestsEntity request : requests) {
            if (assignment.type() != ShiftType.WORK || assignment.start() == null || assignment.end() == null
                    || request.getLeaveStart().isBefore(assignment.start())
                    || request.getLeaveEnd().isAfter(assignment.end())) {
                throw new IllegalArgumentException("司機 ID " + request.getDriverId() + " 在 " + request.getWorkDate()
                        + " 已核准 " + request.getLeaveStart() + " 至 " + request.getLeaveEnd()
                        + " 的預排請假，上班班次須涵蓋該時段");
            }
        }
    }

    static String plannedLeaveReason(DriverLeaveRequestsEntity request) {
        String reason = request.getRequestReason();
        return reason != null && reason.length() <= 255 ? reason : "主管核准預排請假，完整原因見請假紀錄";
    }

    private DriverShiftsEntity newUnassignedShift(Long monthId, DriversEntity driver, LocalDate date, boolean draftOnly) {
        DriverShiftsEntity shift = new DriverShiftsEntity();
        shift.setScheduleMonthId(monthId);
        shift.setDriverId(driver.getId());
        shift.setWorkDate(date);
        shift.setShiftType(ShiftType.UNASSIGNED);
        shift.setWorkStart(driver.getWorkStart());
        shift.setWorkEnd(driver.getWorkEnd());
        shift.setChangeReason("系統建立班表");
        shift.setDraftOnly(draftOnly);
        return shift;
    }

    private DriverShiftsEntity newWorkingShift(Long monthId, DriversEntity driver, LocalDate date) {
        DriverShiftsEntity shift = new DriverShiftsEntity();
        shift.setScheduleMonthId(monthId);
        shift.setDriverId(driver.getId());
        shift.setWorkDate(date);
        shift.setShiftType(ShiftType.WORK);
        shift.setWorkStart(driver.getWorkStart());
        shift.setWorkEnd(driver.getWorkEnd());
        shift.setChangeReason("新到職，系統預設上班");
        return shift;
    }

    private void addMissingDriverShifts(
            ScheduleMonthsEntity month,
            DriversEntity driver,
            LocalDate addFrom
    ) {
        LocalDate monthEnd = YearMonth.from(month.getScheduleMonth()).atEndOfMonth();
        if (addFrom.isAfter(monthEnd)) {
            return;
        }

        Set<LocalDate> existingDates = new HashSet<>();
        for (DriverShiftsEntity shift :
                driverShiftsDAO.findAllByDriverIdAndWorkDateBetweenOrderByWorkDateAsc(
                        driver.getId(), addFrom, monthEnd)) {
            existingDates.add(shift.getWorkDate());
        }

        List<DriverShiftsEntity> newShifts = addFrom.datesUntil(monthEnd.plusDays(1))
                .filter(date -> !existingDates.contains(date))
                .map(date -> month.isRevisionOpen()
                        ? newUnassignedShift(month.getId(), driver, date, true)
                        : newWorkingShift(month.getId(), driver, date))
                .toList();
        saveNewShifts(newShifts, addFrom, monthEnd);
    }

    private LocalDate latest(LocalDate first, LocalDate second) {
        return first.isAfter(second) ? first : second;
    }

    private LocalDate firstEditableDate(ScheduleMonthsEntity month) {
        return month.isRevisionOpen() ? latest(month.getScheduleMonth(), LocalDate.now(TAIPEI).plusDays(1))
                : month.getScheduleMonth();
    }

    private Assignment workingAssignment(DriverShiftDTO dto) {
        LocalTime workStart = dto.getWorkStart();
        LocalTime workEnd = dto.getWorkEnd();
        if (workStart == null || workEnd == null) {
            throw new IllegalArgumentException("上班日必須設定上班與下班時間");
        }
        if (!workEnd.isAfter(workStart)) {
            throw new IllegalArgumentException("下班時間必須晚於上班時間");
        }

        return new Assignment(ShiftType.WORK, workStart, workEnd, normalizeReason(dto.getChangeReason(), "主管安排上班"));
    }

    private String requireReason(String reason) {
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("請假原因不能為空");
        }
        String normalized = reason.trim();
        if (normalized.length() > 255) {
            throw new IllegalArgumentException("修改原因不能超過 255 字元");
        }
        return normalized;
    }

    private String normalizeReason(String reason, String defaultReason) {
        if (reason == null || reason.isBlank()) {
            return defaultReason;
        }
        String normalized = reason.trim();
        if (normalized.length() > 255) {
            throw new IllegalArgumentException("修改原因不能超過 255 字元");
        }
        return normalized;
    }

    private void ensureDraft(ScheduleMonthsEntity month) {
        if (month.getStatus() != ScheduleStatus.DRAFT && !month.isRevisionOpen()) {
            throw new IllegalArgumentException("班表已發布，不能再直接修改");
        }
    }

    private void requireCurrentVersion(DriverShiftsEntity shift, Long submittedVersion) {
        // 舊版後台未送 version；有送的用戶端才執行畫面版本比對。
        if (submittedVersion != null && !Objects.equals(shift.getVersion(), submittedVersion)) {
            throw new IllegalArgumentException("班次已由其他人修改，請重新整理後再儲存");
        }
    }

    private void validateDateRange(LocalDate from, LocalDate to) {
        if (from == null || to == null) {
            throw new IllegalArgumentException("班表起訖日期不能為空");
        }
        if (from.isAfter(to)) {
            throw new IllegalArgumentException("班表起始日期不能晚於結束日期");
        }
    }

    private ScheduleMonthsEntity findMonthEntity(Long id) {
        return scheduleMonthsDAO.findById(id)
                .orElseThrow(() -> new EntityNotFoundException("找不到班表，ID：" + id));
    }

    private ScheduleMonthsEntity findMonthForUpdate(Long id) {
        return scheduleMonthsDAO.findForUpdate(id)
                .orElseThrow(() -> new EntityNotFoundException("找不到班表，ID：" + id));
    }

    private DriverShiftsEntity findShiftEntity(Long id) {
        return driverShiftsDAO.findById(id)
                .orElseThrow(() -> new EntityNotFoundException("找不到班次，ID：" + id));
    }

    private ScheduleMonthDTO toMonthDTO(ScheduleMonthsEntity entity) {
        ScheduleMonthDTO dto = new ScheduleMonthDTO();
        dto.setId(entity.getId());
        dto.setScheduleMonth(entity.getScheduleMonth());
        dto.setStatus(entity.getStatus());
        dto.setGeneratedAt(entity.getGeneratedAt());
        dto.setPublishedAt(entity.getPublishedAt());
        dto.setRevisionOpen(entity.isRevisionOpen());
        return dto;
    }

    private DriverShiftDTO toShiftDTO(DriverShiftsEntity entity) {
        return toShiftDTO(entity, false);
    }

    private DriverShiftDTO toShiftDTO(DriverShiftsEntity entity, boolean draft) {
        Assignment assignment = entity.assignment(draft);
        DriverShiftDTO dto = new DriverShiftDTO();
        dto.setId(entity.getId());
        dto.setScheduleMonthId(entity.getScheduleMonthId());
        dto.setDriverId(entity.getDriverId());
        dto.setWorkDate(entity.getWorkDate());
        dto.setShiftType(assignment.type());
        dto.setWorkStart(assignment.start());
        dto.setWorkEnd(assignment.end());
        dto.setChangeReason(assignment.reason());
        dto.setLastModifiedAt(entity.getLastModifiedAt());
        dto.setVersion(entity.getVersion());
        return dto;
    }
}
