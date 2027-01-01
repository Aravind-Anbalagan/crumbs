package com.crumbs.trade.dto;

import java.util.List;
import lombok.Data;

@Data
public class ChartDataDTO {
    private List<CandleDTO>  candles;
    private List<SRLevelDTO> supportLevels;
    private List<SRLevelDTO> resistanceLevels;
    private TrendDTO         trend;
    private ExpiryLevelDTO expiryLevel;
}
