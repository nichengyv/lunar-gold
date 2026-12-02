package com.demo.catalog;

public class Product {

    private final String name;

    public Product(String name) {
        this.name = name;
    }

    public String name() {
        return name;
    }

    public static Product of(String name) {
        return new Product(name);
    }
}
