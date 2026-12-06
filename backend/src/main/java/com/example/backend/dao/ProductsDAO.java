package com.example.backend.dao;

import com.example.backend.entity.ProductsEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface ProductsDAO extends JpaRepository<ProductsEntity, Long> {
    List<ProductsEntity> findAllByOrderByNameAscCodeAsc();

    @Modifying
    @Query("delete from ProductsEntity product where product.id = :id")
    void deleteCatalogEntry(@Param("id") Long id);
}
