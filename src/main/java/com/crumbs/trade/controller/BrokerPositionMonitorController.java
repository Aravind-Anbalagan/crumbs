package com.crumbs.trade.controller;

import com.crumbs.trade.advisory.AdvisoryLedger;
import com.crumbs.trade.advisory.BrokerPositionMonitorService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/advisory/broker-monitor")
@RequiredArgsConstructor
public class BrokerPositionMonitorController {

    private final BrokerPositionMonitorService monitorService;

    @GetMapping("/positions")
    public List<AdvisoryLedger> openPositions() {
        return monitorService.getOpenBrokerPositions();
    }

    @GetMapping("/positions/closed")
    public List<AdvisoryLedger> closedPositions() {
        return monitorService.getClosedBrokerPositions();
    }

    @PostMapping("/run")
    public BrokerPositionMonitorService.MonitorRunResult runNow(
            @RequestParam(defaultValue = "true") boolean ignoreHours) {
        return monitorService.runCycle(ignoreHours);
    }

    @GetMapping("/config")
    public BrokerPositionMonitorService.MonitorSettings getConfig() {
        return monitorService.getSettings();
    }

    @PutMapping("/config")
    public BrokerPositionMonitorService.MonitorSettings updateConfig(
            @RequestBody BrokerPositionMonitorService.MonitorSettings updated) {
        return monitorService.updateSettings(updated);
    }
}
