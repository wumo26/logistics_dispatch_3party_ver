package com.example.backend.service;

import com.example.backend.constants.ExceptionStatus;
import com.example.backend.constants.ExceptionType;
import com.example.backend.constants.OrderStatus;
import com.example.backend.constants.RouteStatus;
import com.example.backend.dao.DeliveryRecordsDAO;
import com.example.backend.dao.ExceptionCasesDAO;
import com.example.backend.dao.OrdersDAO;
import com.example.backend.dao.RoutesDAO;
import com.example.backend.dto.respones.ExceptionCaseResponse;
import com.example.backend.entity.DeliveryRecordsEntity;
import com.example.backend.entity.ExceptionCasesEntity;
import com.example.backend.entity.OrdersEntity;
import com.example.backend.entity.RoutesEntity;
import jakarta.persistence.EntityNotFoundException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.EnumSet;
import java.util.List;

/** 配送異常、跨日未結及隔日自動重送。 */
@Service
public class DeliveryExceptionService {

    private static final ZoneId TAIPEI = ZoneId.of("Asia/Taipei");

    private final ExceptionCasesDAO exceptionCasesDAO;
    private final DeliveryRecordsDAO deliveryRecordsDAO;
    private final OrdersDAO ordersDAO;
    private final RoutesDAO routesDAO;

    public DeliveryExceptionService(
            ExceptionCasesDAO exceptionCasesDAO,
            DeliveryRecordsDAO deliveryRecordsDAO,
            OrdersDAO ordersDAO,
            RoutesDAO routesDAO
    ) {
        this.exceptionCasesDAO = exceptionCasesDAO;
        this.deliveryRecordsDAO = deliveryRecordsDAO;
        this.ordersDAO = ordersDAO;
        this.routesDAO = routesDAO;
    }

    /** 每分鐘處理跨日未結及到達重送時間的案件。 */
    @Scheduled(cron = "0 * * * * *", zone = "Asia/Taipei")
    @Transactional
    public void queueDueCases() {
        queueDueCases(LocalDateTime.now(TAIPEI));
    }

    /** 查詢前再補掃一次，避免後端在排程時間停機而漏掉案件。 */
    @Transactional
    public List<ExceptionCaseResponse> findPendingConfirmation() {
        queueDueCases(LocalDateTime.now(TAIPEI));
        return exceptionCasesDAO
                .findByStatusAndQueuedAtIsNotNullOrderByQueuedAtAsc(ExceptionStatus.OPEN)
                .stream()
                .map(this::toResponse)
                .toList();
    }

    @Transactional(readOnly = true)
    public List<ExceptionCaseResponse> findAll(ExceptionStatus status, ExceptionType type) {
        return exceptionCasesDAO.findAll().stream()
                .filter(item -> status == null || item.getStatus() == status)
                .filter(item -> type == null || item.getType() == type)
                .sorted((left, right) -> right.getCreatedAt().compareTo(left.getCreatedAt()))
                .map(this::toResponse)
                .toList();
    }

    @Transactional
    public ExceptionCaseResponse closeGeneral(
            Long exceptionCaseId,
            String reviewedBy,
            String resolution
    ) {
        ExceptionCasesEntity exceptionCase = exceptionCasesDAO.findForUpdate(exceptionCaseId)
                .orElseThrow(() -> new EntityNotFoundException(
                        "找不到配送異常，ID：" + exceptionCaseId));
        if (exceptionCase.getType() == ExceptionType.NO_SIGNATURE) {
            throw new IllegalArgumentException("無人簽收由系統排入重送，當日也可恢復原單");
        }
        if (exceptionCase.getType() == ExceptionType.UNSETTLED_ORDER) {
            throw new IllegalArgumentException("跨日未結請確認後續訂單");
        }
        if (exceptionCase.getFollowUpOrderId() != null) {
            throw new IllegalArgumentException("此異常有後續訂單，請使用確認補送");
        }
        if (exceptionCase.getStatus() != ExceptionStatus.OPEN) {
            throw new IllegalArgumentException("此配送異常已經結案");
        }
        exceptionCase.setStatus(ExceptionStatus.CLOSED);
        exceptionCase.setHandledBy(reviewedBy);
        exceptionCase.setHandledAt(LocalDateTime.now(TAIPEI));
        exceptionCase.setResolution(resolution.trim());
        exceptionCasesDAO.save(exceptionCase);
        return toResponse(exceptionCase);
    }

    /** 主管確認後結案，並把後續訂單送入可排車的 CONFIRMED 狀態。 */
    @Transactional
    public ExceptionCaseResponse confirm(Long exceptionCaseId, String reviewedBy) {
        LocalDateTime now = LocalDateTime.now(TAIPEI);
        ExceptionCasesEntity exceptionCase = exceptionCasesDAO.findForUpdate(exceptionCaseId)
                .orElseThrow(() -> new EntityNotFoundException(
                        "找不到配送異常，ID：" + exceptionCaseId));
        if (exceptionCase.getStatus() != ExceptionStatus.OPEN) {
            throw new IllegalArgumentException("此配送異常已經結案");
        }
        if (exceptionCase.getReviewAvailableAt() == null
                || exceptionCase.getReviewAvailableAt().isAfter(now)) {
            throw new IllegalArgumentException("此配送異常尚未到隔日確認時間");
        }
        if (exceptionCase.getQueuedAt() == null) {
            exceptionCase.setQueuedAt(now);
        }
        if (exceptionCase.getType() == ExceptionType.NO_SIGNATURE) {
            releaseNoSignatureOrder(exceptionCase, now);
            if (exceptionCase.getStatus() != ExceptionStatus.CLOSED) {
                throw new IllegalArgumentException("無人簽收補送單已取消或狀態不符，請查閱原單紀錄");
            }
            exceptionCasesDAO.save(exceptionCase);
            return toResponse(exceptionCase);
        }
        if (exceptionCase.getFollowUpOrderId() == null && isGoodsIssue(exceptionCase.getType())) {
            return finishReview(exceptionCase, reviewedBy, now, "主管已確認門市驗收差異，無需補送");
        }
        OrdersEntity followUpOrder;
        if (exceptionCase.getFollowUpOrderId() == null) {
            followUpOrder = createLegacyFollowUpOrder(exceptionCase, now.toLocalDate());
        } else {
            followUpOrder = ordersDAO.findForUpdate(exceptionCase.getFollowUpOrderId())
                    .orElseThrow(() -> new EntityNotFoundException(
                            "找不到後續訂單，ID：" + exceptionCase.getFollowUpOrderId()));
        }
        if (followUpOrder.getStatus() == OrderStatus.PENDING_CONFIRM) {
            followUpOrder.setDeliveryDate(nextDispatchDate(followUpOrder, now.toLocalDate()));
            followUpOrder.setStatus(OrderStatus.CONFIRMED);
            ordersDAO.save(followUpOrder);
        } else if (followUpOrder.getStatus() != OrderStatus.CONFIRMED) {
            throw new IllegalArgumentException(
                    "後續訂單狀態不可確認：" + followUpOrder.getStatus());
        }

        return finishReview(exceptionCase, reviewedBy, now, "主管已確認，後續訂單已送入待排車");
    }

    private boolean isGoodsIssue(ExceptionType type) {
        return type == ExceptionType.SHORTAGE || type == ExceptionType.DAMAGE
                || type == ExceptionType.SHORTAGE_AND_DAMAGE;
    }

    private ExceptionCaseResponse finishReview(
            ExceptionCasesEntity item, String reviewedBy, LocalDateTime now, String resolution) {
        item.setStatus(ExceptionStatus.CLOSED);
        item.setHandledBy(reviewedBy);
        item.setHandledAt(now);
        item.setResolution(resolution);
        exceptionCasesDAO.save(item);
        return toResponse(item);
    }

    /** 舊版異常沒有後續訂單；主管第一次確認時依新規則補建。 */
    private OrdersEntity createLegacyFollowUpOrder(
            ExceptionCasesEntity exceptionCase,
            LocalDate deliveryDate
    ) {
        if (exceptionCase.getOrderId() == null) {
            throw new IllegalArgumentException("此配送異常沒有來源訂單");
        }
        OrdersEntity sourceOrder = ordersDAO.findForUpdate(exceptionCase.getOrderId())
                .orElseThrow(() -> new EntityNotFoundException(
                        "找不到來源訂單，ID：" + exceptionCase.getOrderId()));
        boolean noSignature = exceptionCase.getType() == ExceptionType.NO_SIGNATURE;
        String prefix = exceptionCase.getType() == ExceptionType.UNSETTLED_ORDER ? "UD" : "NS";
        OrdersEntity followUpOrder = RedeliveryOrder.from(sourceOrder, prefix, deliveryDate);
        if (noSignature) {
            followUpOrder.setDisplayOrderNumber(sourceOrder.getDisplayOrderNumber());
        }
        followUpOrder = ordersDAO.save(followUpOrder);

        exceptionCase.setFollowUpOrderId(followUpOrder.getId());
        if (noSignature && sourceOrder.getStatus().isActive()) {
            sourceOrder.setStatus(OrderStatus.NO_SIGNATURE);
            ordersDAO.save(sourceOrder);
        }
        return followUpOrder;
    }

    void queueDueCases(LocalDateTime now) {
        expireUnfinishedOrders(now);
        List<ExceptionCasesEntity> dueCases = exceptionCasesDAO.findDueForUpdate(
                ExceptionStatus.OPEN, now);
        for (ExceptionCasesEntity item : dueCases) {
            if (item.getQueuedAt() == null) {
                item.setQueuedAt(now);
            }
            if (item.getType() == ExceptionType.NO_SIGNATURE) {
                releaseNoSignatureOrder(item, now);
            }
            exceptionCasesDAO.save(item);
        }
    }

    private void expireUnfinishedOrders(LocalDateTime now) {
        var statuses = EnumSet.of(OrderStatus.PENDING_CONFIRM, OrderStatus.CONFIRMED,
                OrderStatus.LOADED, OrderStatus.IN_DELIVERY);
        for (OrdersEntity source : ordersDAO.findExpiredForUpdate(now.toLocalDate(), statuses)) {
            DeliveryRecordsEntity delivery = deliveryRecordsDAO.findFirstByOrderIdOrderByIdDesc(source.getId())
                    .orElse(null);
            if (delivery != null && delivery.getDeliveredAt() != null) {
                continue;
            }
            Long driverId = source.getAssignedDriverId();
            if (driverId == null && source.getRouteId() != null) {
                driverId = routesDAO.findById(source.getRouteId()).map(RoutesEntity::getDriverId).orElse(null);
            }
            OrdersEntity followUp = ordersDAO.save(RedeliveryOrder.from(source, "UD", now.toLocalDate()));

            ExceptionCasesEntity item = new ExceptionCasesEntity();
            item.setType(ExceptionType.UNSETTLED_ORDER);
            item.setOrderId(source.getId());
            item.setAssignedDriverId(driverId);
            item.setDeliveryRecordId(delivery == null ? null : delivery.getId());
            item.setFollowUpOrderId(followUp.getId());
            item.setReviewAvailableAt(now);
            item.setQueuedAt(now);
            item.setCreatedAt(now);
            item.setDescription("預定配送日 " + source.getDeliveryDate() + " 已過，原單未完成配送，已建立新單待主管確認。");
            exceptionCasesDAO.save(item);

            source.setAssignedDriverId(driverId);
            source.setStatus(OrderStatus.FAILED);
            ordersDAO.save(source);
        }
    }

    private void releaseNoSignatureOrder(ExceptionCasesEntity item, LocalDateTime now) {
        OrdersEntity followUp = item.getFollowUpOrderId() == null
                ? createLegacyFollowUpOrder(item, now.toLocalDate())
                : ordersDAO.findForUpdate(item.getFollowUpOrderId()).orElse(null);
        if (followUp == null || (followUp.getStatus() != OrderStatus.PENDING_CONFIRM
                && followUp.getStatus() != OrderStatus.CONFIRMED)) {
            return;
        }
        if (followUp.getStatus() == OrderStatus.PENDING_CONFIRM) {
            followUp.setDeliveryDate(now.toLocalDate());
            followUp.setStatus(OrderStatus.CONFIRMED);
            ordersDAO.save(followUp);
        }
        item.setStatus(ExceptionStatus.CLOSED);
        item.setHandledBy("系統");
        item.setHandledAt(now);
        item.setResolution("系統已沿用原單號，將無人簽收補送單送入當日待排車。");
    }

    private LocalDate nextDispatchDate(OrdersEntity order, LocalDate today) {
        LocalDate candidate = order.getDeliveryDate().isBefore(today)
                ? today
                : order.getDeliveryDate();
        while (routesDAO.findByDateAndWarehouseId(candidate, order.getWarehouseId())
                .stream()
                .anyMatch(route -> route.getStatus() == RouteStatus.PUBLISHED)) {
            candidate = candidate.plusDays(1);
        }
        return candidate;
    }

    public ExceptionCaseResponse toResponse(ExceptionCasesEntity exceptionCase) {
        OrdersEntity sourceOrder = exceptionCase.getOrderId() == null
                ? null
                : ordersDAO.findById(exceptionCase.getOrderId()).orElse(null);
        DeliveryRecordsEntity deliveryRecord = exceptionCase.getDeliveryRecordId() == null
                ? null
                : deliveryRecordsDAO.findById(exceptionCase.getDeliveryRecordId()).orElse(null);
        OrdersEntity followUpOrder = exceptionCase.getFollowUpOrderId() == null
                ? null
                : ordersDAO.findById(exceptionCase.getFollowUpOrderId()).orElse(null);

        return new ExceptionCaseResponse(
                exceptionCase.getId(),
                exceptionCase.getType(),
                exceptionCase.getStatus(),
                exceptionCase.getDescription(),
                sourceOrder == null ? null : sourceOrder.getId(),
                sourceOrder == null ? null : sourceOrder.getDisplayOrderNumber(),
                sourceOrder == null ? null : sourceOrder.getOrderType(),
                exceptionCase.getAssignedDriverId(),
                deliveryRecord == null ? null : deliveryRecord.getId(),
                deliveryRecord == null ? (sourceOrder == null ? null : sourceOrder.getBoxCount())
                        : deliveryRecord.getExpectedBoxCount(),
                deliveryRecord == null ? null : deliveryRecord.getDeliveredBoxCount(),
                deliveryRecord == null ? null : deliveryRecord.getShortageBoxCount(),
                deliveryRecord == null ? null : deliveryRecord.getDamagedBoxCount(),
                deliveryRecord == null ? null : deliveryRecord.getReplacementRequiredBoxCount(),
                followUpOrder == null ? null : followUpOrder.getId(),
                followUpOrder == null ? null : followUpOrder.getDisplayOrderNumber(),
                followUpOrder == null ? null : followUpOrder.getOrderType(),
                followUpOrder == null ? null : followUpOrder.getStatus(),
                followUpOrder == null ? null : followUpOrder.getDeliveryDate(),
                exceptionCase.getReviewAvailableAt(),
                exceptionCase.getQueuedAt(),
                exceptionCase.getCreatedAt(),
                exceptionCase.getHandledBy(),
                exceptionCase.getHandledAt(),
                exceptionCase.getResolution()
        );
    }
}
