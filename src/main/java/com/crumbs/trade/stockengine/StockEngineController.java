package com.crumbs.trade.stockengine;

import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Duration;
import java.util.Collection;
import java.util.List;

@RestController
@RequestMapping("/api/stock-engine")
@RequiredArgsConstructor
public class StockEngineController {

    private final StockMarketDataEngine engine;

    /**
     * One-time / gap historical seeding into `stock_daily_state`.
     */
    @PostMapping("/seed")
    public String seedBaselines() {
        int count = engine.seedMissingOrStaleBaselines();
        return "Seeded " + count + " symbols";
    }

    /**
     * Triggers an immediate batch FULL quote refresh + `indicator` upsert (and optional EOD roll-forward).
     */
    @PostMapping("/refresh")
    public String refreshNow(@RequestParam(defaultValue = "false") boolean rollEod) {
        int count = engine.refreshAllSnapshots(rollEod).size();
        return "Refreshed " + count + " symbols (rollEod=" + rollEod + ")";
    }

    /**
     * Returns live in-memory snapshots or falls back to Postgres (`indicator` + `stock_daily_state` + `futures`).
     */
    @GetMapping(value = "/snapshots", produces = MediaType.APPLICATION_JSON_VALUE)
    public Collection<StockSnapshot> getSnapshots() {
        return engine.getSnapshotsOrLoadFromDb();
    }

    /**
     * Returns a single symbol's latest in-memory snapshot.
     */
    @GetMapping(value = "/snapshots/{symbol}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<StockSnapshot> getSnapshot(@PathVariable String symbol) {
        return engine.getSnapshot(symbol)
                .map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    /**
     * Returns cached deduplicated symbols (pinned Strategy instruments + unique NIFTY 500 / F&O equities).
     */
    @GetMapping(value = "/symbols", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<List<StockMarketDataEngine.SymbolOption>> getUniqueSymbols(
            @RequestParam(name = "q", required = false) String query,
            @RequestParam(name = "limit", defaultValue = "0") int limit) {

        return ResponseEntity.ok()
                .cacheControl(CacheControl.maxAge(Duration.ofMinutes(30)).cachePublic())
                .body(engine.getUniqueSymbols(query, limit));
    }

    /**
     * Forces an immediate refresh of the cached unique symbol list.
     */
    @PostMapping(value = "/symbols/refresh", produces = MediaType.APPLICATION_JSON_VALUE)
    public List<StockMarketDataEngine.SymbolOption> refreshSymbols() {
        return engine.refreshSymbolCache();
    }
}
