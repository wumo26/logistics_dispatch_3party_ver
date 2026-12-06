package com.example.backend.dto.request;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record ProductDTO(
        Long id,
        @NotBlank(message = "請填寫商品代碼") @Size(max = 50, message = "商品代碼不能超過 50 字元") String code,
        @NotBlank(message = "請填寫商品名稱") @Size(max = 100, message = "商品名稱不能超過 100 字元") String name,
        @NotBlank(message = "請填寫商品單位") @Size(max = 20, message = "商品單位不能超過 20 字元") String unit
) {}
