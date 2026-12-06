package com.example.backend.service;

import com.example.backend.constants.OrderType;
import com.example.backend.entity.OrderItemsEntity;
import com.example.backend.entity.OrdersEntity;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/** 從原單建立獨立的配送嘗試，重送時重新點交。 */
final class RedeliveryOrder {
    private RedeliveryOrder() {
    }

    static OrdersEntity from(OrdersEntity source, String prefix, LocalDate deliveryDate) {
        return from(source, prefix, deliveryDate, source.getId());
    }

    static OrdersEntity from(OrdersEntity source, String prefix, LocalDate deliveryDate, Long referenceId) {
        int retryCount = source.getRetryCount() == null ? 1 : source.getRetryCount() + 1;
        String date = deliveryDate.format(DateTimeFormatter.BASIC_ISO_DATE).substring(2);
        String sourceId = Long.toString(referenceId, 36).toUpperCase(Locale.ROOT);
        String retry = Integer.toString(retryCount, 36).toUpperCase(Locale.ROOT);
        OrdersEntity order = new OrdersEntity();
        order.setOrderNumber(prefix + "-" + date + "-" + sourceId + "-" + retry);
        order.setStoreId(source.getStoreId());
        order.setWarehouseId(source.getWarehouseId());
        order.setSourceVendor(source.getSourceVendor());
        order.setItemDescription(source.getItemDescription());
        order.setBoxCount(source.getBoxCount());
        order.setNotes(source.getNotes());
        order.setDeliveryDate(deliveryDate);
        order.setOrderType(OrderType.REDELIVERY);
        order.setParentOrderId(source.getId());
        order.setRetryCount(retryCount);
        copyItems(source, order);
        return order;
    }

    static void copyItems(OrdersEntity sourceOrder, OrdersEntity targetOrder) {
        for (OrderItemsEntity source : sourceOrder.getItems()) {
            OrderItemsEntity copy = new OrderItemsEntity();
            copy.setProductId(source.getProductId());
            copy.setProductCode(source.getProductCode());
            copy.setItemName(source.getItemName());
            copy.setExpectedQuantity(source.getExpectedQuantity());
            copy.setUnit(source.getUnit());
            copy.setSequence(source.getSequence());
            copy.setNotes(source.getNotes());
            targetOrder.addItem(copy);
        }
    }
}
