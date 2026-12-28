package com.crumbs.trade.stockengine;

import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.Collection;

@RestController
@RequestMapping("/api/stock-engine")
@RequiredArgsConstructor
public class StockEngineController {

    private final StockMarketDataEngine engine;

    @PostMapping("/seed")
    public String seedBaselines() {
        int count = engine.seedMissingOrStaleBaselines();
        return "Seeded " + count + " symbols";
    }

    @PostMapping("/refresh")
    public String refreshNow(@RequestParam(defaultValue = "false") boolean rollEod) {
        int count = engine.refreshAllSnapshots(rollEod).size();
        return "Refreshed " + count + " symbols (rollEod=" + rollEod + ")";
    }

    @GetMapping("/snapshots")
    public Collection<StockSnapshot> getSnapshots() {
        return engine.getAllSnapshots().values();
    }
}
