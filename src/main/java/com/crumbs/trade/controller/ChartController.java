package com.crumbs.trade.controller;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.crumbs.trade.dto.ChartDataDTO;
import com.crumbs.trade.service.SRService;

@RestController
@RequestMapping("/api")
public class ChartController {

    @Autowired
    private SRService srService;

    /**
     * Returns chart candles, HTF-only S/R levels (bounded by ADR/AWR/AMR), and Trend.
     * Intraday TFs:   ONE_MINUTE, FIVE_MINUTE, FIFTEEN_MINUTE, THIRTY_MINUTE, ONE_HOUR
     * Positional TFs: ONE_DAY, ONE_WEEK, ONE_MONTH
     */
    @GetMapping(value = "/intraday", produces = MediaType.APPLICATION_JSON_VALUE)
    public ChartDataDTO getIntraday(
            @RequestParam(name = "timeFrame", defaultValue = "FIVE_MINUTE") String timeFrame,
            @RequestParam(name = "name") String name) {

        return srService.analyzeIntraday(name, timeFrame);
    }
}
