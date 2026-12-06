package com.example.backend.service;

import com.example.backend.dao.DeliveryRecordsDAO;
import com.example.backend.dao.ExceptionCasesDAO;
import com.example.backend.dao.OrdersDAO;
import com.example.backend.dao.ProductsDAO;
import com.example.backend.dao.StoresDAO;
import com.example.backend.dao.WarehousesDAO;
import com.example.backend.constants.OrderReviewAction;
import com.example.backend.constants.OrderStatus;
import com.example.backend.constants.ExceptionStatus;
import com.example.backend.constants.ExceptionType;
import com.example.backend.dto.request.OrderReviewRequestDTO;
import com.example.backend.dto.request.OrderItemDTO;
import com.example.backend.dto.request.OrdersDTO;
import com.example.backend.entity.OrderItemsEntity;
import com.example.backend.entity.OrdersEntity;
import jakarta.persistence.EntityNotFoundException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

@Service
@Transactional
public class OrdersService {

    private static final Set<ExceptionType> RETAINED_SOURCE_TYPES =
            Set.of(ExceptionType.NO_SIGNATURE, ExceptionType.UNSETTLED_ORDER);
    private final OrdersDAO ordersDAO;
    private final ExceptionCasesDAO exceptionCasesDAO;
    private final DeliveryRecordsDAO deliveryRecordsDAO;
    private final StoresDAO storesDAO;
    private final WarehousesDAO warehousesDAO;
    private final OrderDispatchEligibilityService dispatchEligibilityService;
    private final ProductsDAO productsDAO;

    public OrdersService(
            OrdersDAO ordersDAO,
            ExceptionCasesDAO exceptionCasesDAO,
            DeliveryRecordsDAO deliveryRecordsDAO,
            StoresDAO storesDAO,
            WarehousesDAO warehousesDAO,
            OrderDispatchEligibilityService dispatchEligibilityService,
            ProductsDAO productsDAO
    ) {
        this.ordersDAO = ordersDAO;
        this.exceptionCasesDAO = exceptionCasesDAO;
        this.deliveryRecordsDAO = deliveryRecordsDAO;
        this.storesDAO = storesDAO;
        this.warehousesDAO = warehousesDAO;
        this.dispatchEligibilityService = dispatchEligibilityService;
        this.productsDAO = productsDAO;
    }

    @Transactional(readOnly = true)
    public List<OrdersDTO> findAll() {
        var heldOrders = new HashSet<>(exceptionCasesDAO.findFollowUpOrderIds(ExceptionStatus.OPEN));
        List<OrdersEntity> visibleOrders = ordersDAO.findAll().stream()
                .filter(order -> !heldOrders.contains(order.getId()))
                .toList();
        return toReadDTOs(visibleOrders);
    }

    @Transactional(readOnly = true)
    public OrdersDTO findById(Long id) {
        return toReadDTOs(List.of(findEntity(id))).getFirst();
    }

    public OrdersDTO create(OrdersDTO dto) {
        if (ordersDAO.existsByOrderNumber(dto.getOrderNumber())) {
            throw new IllegalArgumentException("訂單編號已存在：" + dto.getOrderNumber());
        }
        dispatchEligibilityService.assertEligible(dto.getStoreId(), dto.getWarehouseId());
        OrdersEntity entity = new OrdersEntity();
        apply(dto, entity);
        entity.setStatus(OrderStatus.PENDING_CONFIRM);
        return toDTO(ordersDAO.save(entity));
    }

    @Transactional(readOnly = true)
    public List<OrdersDTO> findByDeliveryDateAndWarehouseId(LocalDate date, Long warehouseId) {
        return toReadDTOs(ordersDAO.findByDeliveryDateAndWarehouseId(date, warehouseId));
    }

    public List<OrdersDTO> createAll(List<OrdersDTO> dtos) {
        Set<String> seen = new HashSet<>();
        List<OrdersEntity> entities = dtos.stream().map(dto -> {
            if (!seen.add(dto.getOrderNumber())) {
                throw new IllegalArgumentException("同一批資料中訂單編號重複：" + dto.getOrderNumber());
            }
            if (ordersDAO.existsByOrderNumber(dto.getOrderNumber())) {
                throw new IllegalArgumentException("訂單編號已存在：" + dto.getOrderNumber());
            }
            OrdersEntity entity = new OrdersEntity();
            apply(dto, entity);
            entity.setStatus(OrderStatus.PENDING_CONFIRM);
            return entity;
        }).toList();
        return ordersDAO.saveAll(entities).stream().map(this::toDTO).toList();
    }

    public OrdersDTO update(Long id, OrdersDTO dto) {
        OrdersEntity entity = findEditableOrder(id);
        if (entity.getRouteId() != null) {
            throw new IllegalArgumentException("訂單已排入路線，請先撤回並解除編組後再修改");
        }
        validateStatusTransition(entity.getStatus(), dto.getStatus());
        if (!entity.getDisplayOrderNumber().equals(dto.getOrderNumber())) {
            if (!entity.getOrderNumber().equals(entity.getDisplayOrderNumber())) {
                throw new IllegalArgumentException("無人簽收補送單須沿用原單號");
            }
            if (ordersDAO.existsByOrderNumber(dto.getOrderNumber())) {
                throw new IllegalArgumentException("訂單編號已存在：" + dto.getOrderNumber());
            }
        }
        OrderStatus statusAfterEdit = dto.getStatus() == null ? entity.getStatus() : dto.getStatus();
        if (statusAfterEdit == OrderStatus.CONFIRMED || !Objects.equals(entity.getStoreId(), dto.getStoreId())
                || !Objects.equals(entity.getWarehouseId(), dto.getWarehouseId())) {
            dispatchEligibilityService.assertEligible(dto.getStoreId(), dto.getWarehouseId());
        }
        apply(dto, entity);
        return toDTO(ordersDAO.save(entity));
    }

    public void delete(Long id) {
        OrdersEntity entity = findEditableOrder(id);
        if (entity.getRouteId() != null) {
            throw new IllegalArgumentException("訂單已排入路線，不能刪除");
        }
        if (entity.getStatus() != OrderStatus.PENDING_CONFIRM
                && entity.getStatus() != OrderStatus.CANCELLED) {
            throw new IllegalArgumentException("只有待確認或已取消訂單可以刪除");
        }
        ordersDAO.delete(entity);
    }

    public OrdersDTO review(Long id, OrderReviewRequestDTO request) {
        OrdersEntity entity = findEditableOrder(id);
        if (request.getAction() == OrderReviewAction.CONFIRM) {
            if (entity.getStatus() != OrderStatus.PENDING_CONFIRM) {
                throw new IllegalArgumentException("只有待確認訂單可以確認");
            }
            applyReviewFields(request, entity);
            dispatchEligibilityService.assertEligible(entity.getStoreId(), entity.getWarehouseId());
            entity.setStatus(OrderStatus.CONFIRMED);
        } else if (request.getAction() == OrderReviewAction.UPDATE) {
            requireEditable(entity);
            applyReviewFields(request, entity);
            if (entity.getStatus() == OrderStatus.CONFIRMED || request.getStoreId() != null
                    || request.getWarehouseId() != null) {
                dispatchEligibilityService.assertEligible(entity.getStoreId(), entity.getWarehouseId());
            }
        } else if (request.getAction() == OrderReviewAction.REJECT
                || request.getAction() == OrderReviewAction.CANCEL) {
            requireEditable(entity);
            if (request.getReason() == null || request.getReason().isBlank()) {
                throw new IllegalArgumentException("拒絕或取消訂單時必須填寫原因");
            }
            String prefix = request.getAction() == OrderReviewAction.REJECT ? "拒絕原因：" : "取消原因：";
            entity.setNotes(appendNote(entity.getNotes(), prefix + request.getReason().trim()));
            entity.setStatus(OrderStatus.CANCELLED);
        } else {
            throw new IllegalArgumentException("不支援的訂單操作");
        }
        return toDTO(ordersDAO.save(entity));
    }

    private OrdersEntity findEntity(Long id) {
        return ordersDAO.findById(id).orElseThrow(() -> new EntityNotFoundException("找不到訂單，ID：" + id));
    }

    private OrdersEntity findEditableOrder(Long id) {
        OrdersEntity order = ordersDAO.findForUpdate(id)
                .orElseThrow(() -> new EntityNotFoundException("找不到訂單，ID：" + id));
        if (exceptionCasesDAO.existsByFollowUpOrderIdAndStatus(id, ExceptionStatus.OPEN)) {
            throw new IllegalArgumentException("此補送單由異常中心處理");
        }
        if ((order.getStatus() == OrderStatus.FAILED || order.getStatus() == OrderStatus.NO_SIGNATURE)
                && exceptionCasesDAO.existsByOrderIdAndTypeIn(id, RETAINED_SOURCE_TYPES)) {
            throw new IllegalArgumentException("此訂單已留存配送異常，原單紀錄不能修改");
        }
        return order;
    }

    private void apply(OrdersDTO dto, OrdersEntity entity) {
        if (entity.getOrderNumber() == null || entity.getOrderNumber().equals(entity.getDisplayOrderNumber())) {
            entity.setOrderNumber(dto.getOrderNumber());
        }
        entity.setStoreId(dto.getStoreId());
        entity.setWarehouseId(dto.getWarehouseId());
        entity.setSourceVendor(dto.getSourceVendor());
        entity.setItemDescription(dto.getItemDescription());
        applyItems(dto.getItems(), entity);
        entity.setBoxCount(dto.getBoxCount());
        entity.setNotes(dto.getNotes());
        entity.setDeliveryDate(dto.getDeliveryDate());
        entity.setAssignedVehicleId(dto.getAssignedVehicleId());
        entity.setAssignedDriverId(dto.getAssignedDriverId());
        entity.setSequence(dto.getSequence());
        if (dto.getStatus() != null) {
            entity.setStatus(dto.getStatus());
        }
    }

    private void applyItems(List<OrderItemDTO> itemDTOs, OrdersEntity order) {
        // 舊版呼叫端沒有 items 欄位時保留既有明細；明確傳 [] 才代表清空。
        if (itemDTOs == null) {
            return;
        }
        var previousItems = order.getItems().stream().filter(item -> item.getId() != null)
                .collect(Collectors.toMap(OrderItemsEntity::getId, item -> item));
        List<OrderItemsEntity> items = new ArrayList<>(itemDTOs.size());
        int fallbackSequence = 1;
        for (OrderItemDTO itemDTO : itemDTOs) {
            OrderItemsEntity previous = previousItems.remove(itemDTO.getId());
            OrderItemsEntity item = resolveItem(itemDTO, previous);
            item.setExpectedQuantity(itemDTO.getExpectedQuantity());
            item.setSequence(itemDTO.getSequence() == null ? fallbackSequence : itemDTO.getSequence());
            item.setNotes(trimToNull(itemDTO.getNotes()));
            items.add(item);
            fallbackSequence++;
        }
        order.getItems().clear();
        items.forEach(order::addItem);
    }

    private OrderItemsEntity resolveItem(OrderItemDTO dto, OrderItemsEntity previous) {
        Long productId = dto.getProductId();
        if (previous != null && (productId != null
                ? productId.equals(previous.getProductId())
                : Objects.equals(trimToNull(dto.getProductCode()), previous.getProductCode())
                    && Objects.equals(trimToNull(dto.getItemName()), previous.getItemName())
                    && Objects.equals(trimToNull(dto.getUnit()), previous.getUnit()))) {
            if (Objects.equals(dto.getExpectedQuantity(), previous.getExpectedQuantity())) {
                return previous;
            }
            OrderItemsEntity item = new OrderItemsEntity();
            item.setProductId(previous.getProductId());
            item.setProductCode(previous.getProductCode());
            item.setItemName(previous.getItemName());
            item.setUnit(previous.getUnit());
            return item;
        }

        OrderItemsEntity item = new OrderItemsEntity();
        if (productId != null) {
            var product = productsDAO.findById(productId)
                    .orElseThrow(() -> new IllegalArgumentException("找不到所選商品，請重新整理商品清單"));
            item.setProductId(product.getId());
            item.setProductCode(product.getCode());
            item.setItemName(product.getName());
            item.setUnit(product.getUnit());
        } else {
            item.setProductCode(trimToNull(dto.getProductCode()));
            item.setItemName(dto.getItemName().trim());
            item.setUnit(dto.getUnit().trim());
        }
        return item;
    }

    private void applyReviewFields(OrderReviewRequestDTO request, OrdersEntity entity) {
        if (request.getStoreId() != null) {
            if (!storesDAO.existsById(request.getStoreId())) {
                throw new IllegalArgumentException("門市不存在，ID：" + request.getStoreId());
            }
            entity.setStoreId(request.getStoreId());
        }
        if (request.getWarehouseId() != null) {
            if (!warehousesDAO.existsById(request.getWarehouseId())) {
                throw new IllegalArgumentException("倉庫不存在，ID：" + request.getWarehouseId());
            }
            entity.setWarehouseId(request.getWarehouseId());
        }
        if (request.getBoxCount() != null) {
            entity.setBoxCount(request.getBoxCount());
        }
        if (request.getDeliveryDate() != null) {
            entity.setDeliveryDate(request.getDeliveryDate());
        }
        if (request.getSourceVendor() != null) {
            entity.setSourceVendor(request.getSourceVendor().trim());
        }
        if (request.getItemDescription() != null) {
            entity.setItemDescription(request.getItemDescription().trim());
        }
        if (request.getItems() != null) {
            applyItems(request.getItems(), entity);
        }
        if (request.getNotes() != null) {
            entity.setNotes(request.getNotes().trim());
        }
    }

    private void requireEditable(OrdersEntity entity) {
        if (entity.getRouteId() != null) {
            throw new IllegalArgumentException("訂單已排入路線，請先撤回並解除編組後再修改");
        }
        if (entity.getStatus() != OrderStatus.PENDING_CONFIRM
                && entity.getStatus() != OrderStatus.CONFIRMED) {
            throw new IllegalArgumentException("目前訂單狀態不能修改或取消：" + entity.getStatus());
        }
    }

    private void validateStatusTransition(OrderStatus current, OrderStatus requested) {
        if (requested == null || requested == current) {
            return;
        }
        if (current == OrderStatus.PENDING_CONFIRM
                && (requested == OrderStatus.CONFIRMED || requested == OrderStatus.CANCELLED)) {
            return;
        }
        if (current == OrderStatus.CONFIRMED && requested == OrderStatus.CANCELLED) {
            return;
        }
        throw new IllegalArgumentException(
                "訂單狀態不可由 " + current + " 直接改為 " + requested);
    }

    private String appendNote(String original, String addition) {
        if (original == null || original.isBlank()) {
            return addition;
        }
        String combined = original + "；" + addition;
        return combined.length() <= 500 ? combined : combined.substring(0, 500);
    }

    private List<OrdersDTO> toReadDTOs(List<OrdersEntity> orders) {
        List<Long> completedOrderIds = orders.stream()
                .filter(order -> order.getStatus() == OrderStatus.COMPLETED)
                .map(OrdersEntity::getId).toList();
        Map<Long, LocalDate> completionDates = completedOrderIds.isEmpty() ? Map.of()
                : deliveryRecordsDAO.findOrderCompletionTimes(completedOrderIds).stream()
                        .collect(Collectors.toMap(DeliveryRecordsDAO.OrderCompletion::getOrderId,
                                completion -> completion.getDeliveredAt().toLocalDate()));
        return orders.stream().map(order -> {
            OrdersDTO dto = toDTO(order);
            if (order.getStatus() == OrderStatus.COMPLETED) {
                dto.setCompletionDate(completionDates.get(order.getId()));
            }
            return dto;
        }).toList();
    }

    private OrdersDTO toDTO(OrdersEntity entity) {
        OrdersDTO dto = new OrdersDTO();
        dto.setId(entity.getId());
        dto.setOrderNumber(entity.getDisplayOrderNumber());
        dto.setStoreId(entity.getStoreId());
        dto.setWarehouseId(entity.getWarehouseId());
        dto.setSourceVendor(entity.getSourceVendor());
        dto.setItemDescription(entity.getItemDescription());
        dto.setItems(entity.getItems().stream().map(this::toItemDTO).toList());
        dto.setBoxCount(entity.getBoxCount());
        dto.setNotes(entity.getNotes());
        dto.setDeliveryDate(entity.getDeliveryDate());
        dto.setStatus(entity.getStatus());
        dto.setAssignedVehicleId(entity.getAssignedVehicleId());
        dto.setAssignedDriverId(entity.getAssignedDriverId());
        dto.setSequence(entity.getSequence());
        dto.setCreatedAt(entity.getCreatedAt());
        dto.setUpdatedAt(entity.getUpdatedAt());
        return dto;
    }

    private OrderItemDTO toItemDTO(OrderItemsEntity entity) {
        OrderItemDTO dto = new OrderItemDTO();
        dto.setId(entity.getId());
        dto.setProductId(entity.getProductId());
        dto.setProductCode(entity.getProductCode());
        dto.setItemName(entity.getItemName());
        dto.setExpectedQuantity(entity.getExpectedQuantity());
        dto.setUnit(entity.getUnit());
        dto.setSequence(entity.getSequence());
        dto.setNotes(entity.getNotes());
        dto.setLoadedQuantity(entity.getLoadedQuantity());
        dto.setCheckedAt(entity.getCheckedAt());
        dto.setCheckedByDriverId(entity.getCheckedByDriverId());
        dto.setLoadingNotes(entity.getLoadingNotes());
        dto.setLoadingMismatchReported(entity.isLoadingMismatchReported());
        return dto;
    }

    private String trimToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
