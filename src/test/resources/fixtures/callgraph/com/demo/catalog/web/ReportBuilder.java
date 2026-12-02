package com.demo.catalog.web;

import com.demo.catalog.CatalogService;
import com.demo.catalog.Product;

import static com.demo.catalog.Product.of;

public class ReportBuilder {

    public String build() {
        Product product = of("report");
        return product.name();
    }

    public void logAll(String... ids) {
        for (String id : ids) {
            log(id);
        }
        java.util.Arrays.asList(ids).forEach(this::log);
    }

    private void log(String id) {
    }

    static class Formatter {

        private final CatalogService service;

        Formatter(CatalogService service) {
            this.service = service;
        }

        String format(String id) {
            return service.find(id).name();
        }
    }
}
