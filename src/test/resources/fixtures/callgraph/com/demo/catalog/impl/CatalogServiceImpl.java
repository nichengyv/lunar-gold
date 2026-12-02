package com.demo.catalog.impl;

import com.demo.catalog.CatalogService;
import com.demo.catalog.Product;

import java.util.List;

public class CatalogServiceImpl implements CatalogService {

    private final List<Product> products;

    public CatalogServiceImpl(List<Product> products) {
        this.products = products;
    }

    @Override
    public Product find(String id) {
        return products.stream()
                .filter((Product product) -> product.name().equals(id))
                .findFirst()
                .orElseGet(() -> fallback(id));
    }

    private Product fallback(String id) {
        return Product.of(id);
    }
}
