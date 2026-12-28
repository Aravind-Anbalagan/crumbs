package com.crumbs.trade.advisory;

import lombok.Data;

@Data
public class MonitorSettings {
    private boolean enabled = true;
    private int intervalMinutes = 15;
    private int criticalIntervalMinutes = 3;
    private boolean crossBrokerGrouping = false;
    private boolean bypassMarketHours = false;
    private double oiUnwindWatchPct = 30.0;
    private double oiUnwindWarnPct = 45.0;
    private double oiWallWeakRatio = 0.70;
    private double unhedgedLossWarn = 5000.0;
    private double unhedgedLossCritical = 10000.0;
    private double lossStepAlert = 3000.0;
    private double profitGivebackPct = 40.0;
    private double profitGivebackMinPeak = 3000.0;
    private double deltaWarnThreshold = 0.40;
    private int gammaDteThreshold = 2;
    private String nseStart = "09:15";
    private String nseEnd = "15:30";
    private String mcxStart = "09:00";
    private String mcxEnd = "23:55";
}
