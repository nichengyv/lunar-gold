package com.demo.catalog.web;

import com.demo.catalog.CatalogService;
import com.demo.catalog.Product;
import com.demo.catalog.impl.CatalogServiceImpl;

public class CatalogController {

    private final CatalogService service;

    public CatalogController(CatalogService service) {
        this.service = service;
    }

    public String show(String id) {
        Product product = service.find(id);
        return product.name();
    }

    public Product promo(CatalogServiceImpl impl) {
        return impl.featured();
    }

    public String broken(String id) {
        return unknown(source(id)).toString();
    }

    private CatalogService source(String id) {
        return service;
    }

    private Object unknown(Object value) {
        return value;
    }
}
