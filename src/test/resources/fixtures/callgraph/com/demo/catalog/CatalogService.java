package com.demo.catalog;

public interface CatalogService {

    Product find(String id);

    default Product featured() {
        return Product.of("featured");
    }
}
