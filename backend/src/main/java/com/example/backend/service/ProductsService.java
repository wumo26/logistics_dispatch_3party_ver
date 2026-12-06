package com.example.backend.service;

import com.example.backend.dao.ProductsDAO;
import com.example.backend.dto.request.ProductDTO;
import com.example.backend.entity.ProductsEntity;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
@Transactional(readOnly = true)
public class ProductsService {
    private final ProductsDAO productsDAO;

    public ProductsService(ProductsDAO productsDAO) {
        this.productsDAO = productsDAO;
    }

    public List<ProductDTO> findAll() {
        return productsDAO.findAllByOrderByNameAscCodeAsc().stream().map(this::toDTO).toList();
    }

    @Transactional
    public ProductDTO create(ProductDTO request) {
        ProductsEntity product = new ProductsEntity(request.code().trim(), request.name().trim(), request.unit().trim());
        try {
            return toDTO(productsDAO.saveAndFlush(product));
        } catch (DataIntegrityViolationException exception) {
            throw new IllegalArgumentException("商品代碼已存在：" + product.getCode(), exception);
        }
    }

    @Transactional
    public void delete(Long id) {
        productsDAO.deleteCatalogEntry(id);
    }

    private ProductDTO toDTO(ProductsEntity product) {
        return new ProductDTO(product.getId(), product.getCode(), product.getName(), product.getUnit());
    }
}
