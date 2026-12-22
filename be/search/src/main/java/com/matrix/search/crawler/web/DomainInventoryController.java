package com.matrix.search.crawler.web;

import com.matrix.search.crawler.domain.DomainInventory;
import com.matrix.search.crawler.domain.DomainInventory.DomainSnapshot;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/crawler")
@RequiredArgsConstructor
@Tag(name = "Crawler")
public class DomainInventoryController {

    private final DomainInventory inventory;

    @Operation(summary = "List discovered hosts and their crawl outcomes")
    @GetMapping("/domains")
    public List<DomainSnapshot> domains() {
        return inventory.list();
    }
}
