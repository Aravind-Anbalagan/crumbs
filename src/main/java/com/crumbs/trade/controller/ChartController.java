package com.crumbs.trade.controller;

import java.time.Duration;
import java.util.List;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.crumbs.trade.dto.ChartDataDTO;
import com.crumbs.trade.service.SRService;
import com.crumbs.trade.stockengine.StockMarketDataEngine;

@RestController
@RequestMapping("/api")
public class ChartController {

    @Autowired
    private SRService srService;

    @Autowired
    private StockMarketDataEngine stockMarketDataEngine;

    /**
     * Returns chart candles, HTF-only S/R levels (bounded by ADR/AWR/AMR), and Trend.
     * Works for Strategy instruments (NIFTY, CRUDEOIL) and any NSE equity resolved via StockMarketDataEngine.
     * Intraday TFs:   ONE_MINUTE, FIVE_MINUTE, FIFTEEN_MINUTE, THIRTY_MINUTE, ONE_HOUR
     * Positional TFs: ONE_DAY, ONE_WEEK, ONE_MONTH
     */
    @GetMapping(value = "/intraday", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ChartDataDTO> getIntraday(
            @RequestParam(name = "timeFrame", defaultValue = "MULTI") String timeFrame,
            @RequestParam(name = "name") String name) {

        ChartDataDTO dto = srService.analyzeIntraday(name, timeFrame);
        if (dto == null) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(dto);
    }

    /**
     * Delegates to StockMarketDataEngine's cached deduplicated symbol list
     * (pinned Strategy instruments + unique NIFTY 500 / F&O / Futures equities).
     */
    @GetMapping(value = "/intraday/symbols", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<List<StockMarketDataEngine.SymbolOption>> getSymbols(
            @RequestParam(name = "q", required = false) String query,
            @RequestParam(name = "limit", defaultValue = "0") int limit) {

        return ResponseEntity.ok()
                .cacheControl(CacheControl.maxAge(Duration.ofMinutes(30)).cachePublic())
                .body(stockMarketDataEngine.getUniqueSymbols(query, limit));
    }

    /**
     * Forces an immediate refresh of the cached symbol list inside StockMarketDataEngine.
     */
    @PostMapping(value = "/intraday/symbols/refresh", produces = MediaType.APPLICATION_JSON_VALUE)
    public List<StockMarketDataEngine.SymbolOption> refreshSymbols() {
        return stockMarketDataEngine.refreshSymbolCache();
    }
}
