package com.crumbs.trade.controller;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import com.crumbs.trade.dto.DualVwapDtos.BoardResponse;
import com.crumbs.trade.service.DualVwapOrderService;

import lombok.RequiredArgsConstructor;

@RestController
@RequestMapping("/api/dual-vwap")
@RequiredArgsConstructor
public class DualVwapController {

    private final DualVwapOrderService dualVwapOrderService;

    @GetMapping("/board")
    public ResponseEntity<BoardResponse> getBoard(
            @RequestParam(required = false) String symbol) {
        return ResponseEntity.ok(dualVwapOrderService.buildBoard(symbol));
    }

    @GetMapping("/board/{symbol}")
    public ResponseEntity<BoardResponse> getSymbolBoard(@PathVariable String symbol) {
        return ResponseEntity.ok(dualVwapOrderService.buildBoard(symbol));
    }
}