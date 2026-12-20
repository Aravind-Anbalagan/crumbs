package com.crumbs.trade.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.springframework.stereotype.Service;

import com.crumbs.trade.dto.CandleDTO;
import com.crumbs.trade.dto.TrendDTO;

@Service
public class TrendService {

    private static final int    EMA_FAST          = 20;
    private static final int    EMA_SLOW          = 50;
    private static final int    EMA_FAST_FALLBACK = 9;
    private static final int    EMA_SLOW_FALLBACK = 21;
    private static final int    ADX_PERIOD        = 14;
    private static final int    ADX_FALLBACK      = 7;
    private static final double ADX_THRESHOLD     = 20.0;

    /** Maps each chart timeframe (Intraday & Positional) to its higher ("boss") timeframe. */
    public String parentTimeFrame(String tf) {
        if (tf == null) return "ONE_DAY";
        return switch (tf.toUpperCase()) {
            case "ONE_MINUTE"     -> "FIFTEEN_MINUTE";
            case "FIVE_MINUTE"    -> "ONE_HOUR";
            case "FIFTEEN_MINUTE" -> "ONE_HOUR";
            case "THIRTY_MINUTE"  -> "ONE_DAY";
            case "ONE_HOUR"       -> "ONE_DAY";
            case "ONE_DAY"        -> "ONE_WEEK";
            case "ONE_WEEK"       -> "ONE_MONTH";
            case "ONE_MONTH"      -> "ONE_MONTH";
            default               -> "ONE_DAY";
        };
    }

    public TrendDTO analyze(List<CandleDTO> candles, String tf,
                            List<CandleDTO> htfCandles, String htfTf) {
        TrendDTO dto = new TrendDTO();
        dto.setHtfTimeFrame(htfTf);

        TfResult cur = evaluateTf(candles);
        TfResult htf = (htfCandles == null || htfCandles.isEmpty()) ? cur : evaluateTf(htfCandles);

        dto.setTfTrend(cur.dir);
        dto.setHtfTrend(htf.dir);
        dto.setAdx(round1(cur.adx));
        dto.setHtfAdx(round1(htf.adx));
        dto.setEma20(round2(cur.emaFast));
        dto.setEma50(round2(cur.emaSlow));

        // HTF leads the trend strength gate so LTF pullbacks/pauses at support aren't blocked
        boolean htfStrong = !htf.adxComputed || htf.adx >= ADX_THRESHOLD;
        String  zoneNote  = cur.pullback ? " (pullback zone)" : "";

        if ("UP".equals(htf.dir) && "UP".equals(cur.dir) && htfStrong) {
            dto.setDirection("UP");
            dto.setAllowedSide("BUY");
            dto.setReason(shortTf(htfTf) + " & " + shortTf(tf) + " UP" + zoneNote
                    + " (" + shortTf(htfTf) + " ADX " + dto.getHtfAdx() + ") — BUY only at HTF support.");
        } else if ("DOWN".equals(htf.dir) && "DOWN".equals(cur.dir) && htfStrong) {
            dto.setDirection("DOWN");
            dto.setAllowedSide("SELL");
            dto.setReason(shortTf(htfTf) + " & " + shortTf(tf) + " DOWN" + zoneNote
                    + " (" + shortTf(htfTf) + " ADX " + dto.getHtfAdx() + ") — SELL only at HTF resistance.");
        } else {
            dto.setDirection("SIDEWAYS");
            dto.setAllowedSide("NONE");
            if (!htfStrong) {
                dto.setReason("Weak " + shortTf(htfTf) + " trend (ADX " + dto.getHtfAdx()
                        + " < " + (int) ADX_THRESHOLD + ") — stay out.");
            } else {
                dto.setReason("Timeframes not aligned (" + shortTf(htfTf) + ": " + htf.dir
                        + ", " + shortTf(tf) + ": " + cur.dir + ") — wait for alignment.");
            }
        }
        return dto;
    }

    private record TfResult(String dir, boolean pullback, double emaFast, double emaSlow,
                            double adx, boolean adxComputed) {}

    private TfResult evaluateTf(List<CandleDTO> raw) {
        if (raw == null || raw.isEmpty()) {
            return new TfResult("SIDEWAYS", false, 0, 0, 0, false);
        }

        // Deduplicate and sort chronologically
        Map<Long, CandleDTO> ordered = new TreeMap<>();
        for (CandleDTO c : raw) {
            if (c == null || c.getHigh() == null || c.getLow() == null || c.getClose() == null) continue;
            ordered.put(c.getTime(), c);
        }
        List<CandleDTO> cs = new ArrayList<>(ordered.values());
        int n = cs.size();

        int fastPeriod, slowPeriod;
        if (n >= EMA_SLOW) {
            fastPeriod = EMA_FAST;
            slowPeriod = EMA_SLOW;
        } else if (n >= EMA_SLOW_FALLBACK) {
            fastPeriod = EMA_FAST_FALLBACK;
            slowPeriod = EMA_SLOW_FALLBACK;
        } else {
            return new TfResult("SIDEWAYS", false, 0, 0, 0, false);
        }

        double close   = cs.get(n - 1).getClose().doubleValue();
        double emaFast = ema(cs, fastPeriod);
        double emaSlow = ema(cs, slowPeriod);

        boolean adxComputed = false;
        double  adxVal      = 0.0;
        if (n >= ADX_PERIOD * 2 + 1) {
            adxVal      = adx(cs, ADX_PERIOD);
            adxComputed = true;
        } else if (n >= ADX_FALLBACK * 2 + 1) {
            adxVal      = adx(cs, ADX_FALLBACK);
            adxComputed = true;
        }

        String  dir      = "SIDEWAYS";
        boolean pullback = false;
        if (emaFast > emaSlow && close >= emaSlow) {
            dir      = "UP";
            pullback = close < emaFast;
        } else if (emaFast < emaSlow && close <= emaSlow) {
            dir      = "DOWN";
            pullback = close > emaFast;
        }

        return new TfResult(dir, pullback, emaFast, emaSlow, adxVal, adxComputed);
    }

    private double ema(List<CandleDTO> cs, int period) {
        double sum = 0;
        for (int i = 0; i < period; i++) sum += cs.get(i).getClose().doubleValue();
        double val = sum / period;
        double k   = 2.0 / (period + 1);
        for (int i = period; i < cs.size(); i++) {
            double c = cs.get(i).getClose().doubleValue();
            val = c * k + val * (1.0 - k);
        }
        return val;
    }

    private double adx(List<CandleDTO> cs, int period) {
        int n = cs.size();
        if (n < period * 2 + 1) return 0;

        double smTR = 0, smPlus = 0, smMinus = 0;
        for (int i = 1; i <= period; i++) {
            double[] d = dmTr(cs.get(i - 1), cs.get(i));
            smTR += d[0]; smPlus += d[1]; smMinus += d[2];
        }

        double dxSum = dx(smTR, smPlus, smMinus);
        double adx   = 0;

        for (int i = period + 1; i < n; i++) {
            double[] d = dmTr(cs.get(i - 1), cs.get(i));
            smTR    = smTR    - (smTR    / period) + d[0];
            smPlus  = smPlus  - (smPlus  / period) + d[1];
            smMinus = smMinus - (smMinus / period) + d[2];

            double curDx = dx(smTR, smPlus, smMinus);
            if (i < period * 2) {
                dxSum += curDx;
                if (i == period * 2 - 1) adx = dxSum / period;
            } else {
                adx = ((adx * (period - 1)) + curDx) / period;
            }
        }
        return adx;
    }

    private double[] dmTr(CandleDTO prev, CandleDTO cur) {
        double h  = cur.getHigh().doubleValue(),  l  = cur.getLow().doubleValue();
        double ph = prev.getHigh().doubleValue(), pl = prev.getLow().doubleValue(), pc = prev.getClose().doubleValue();
        double tr      = Math.max(h - l, Math.max(Math.abs(h - pc), Math.abs(l - pc)));
        double upMove  = h - ph;
        double dnMove  = pl - l;
        double plusDM  = (upMove > dnMove && upMove > 0) ? upMove : 0;
        double minusDM = (dnMove > upMove && dnMove > 0) ? dnMove : 0;
        return new double[]{ tr, plusDM, minusDM };
    }

    private double dx(double tr, double plusDM, double minusDM) {
        if (tr <= 0) return 0;
        double pdi = 100.0 * plusDM / tr;
        double mdi = 100.0 * minusDM / tr;
        double sum = pdi + mdi;
        return sum == 0 ? 0 : 100.0 * Math.abs(pdi - mdi) / sum;
    }

    private String shortTf(String tf) {
        if (tf == null) return "1D";
        return switch (tf.toUpperCase()) {
            case "ONE_MINUTE"     -> "1m";
            case "FIVE_MINUTE"    -> "5m";
            case "FIFTEEN_MINUTE" -> "15m";
            case "THIRTY_MINUTE"  -> "30m";
            case "ONE_HOUR"       -> "1H";
            case "ONE_DAY"        -> "1D";
            case "ONE_WEEK"       -> "1W";
            case "ONE_MONTH"      -> "1M";
            default               -> tf;
        };
    }

    private double round1(double v) { return Double.isFinite(v) ? Math.round(v * 10.0) / 10.0 : 0.0; }
    private double round2(double v) { return Double.isFinite(v) ? Math.round(v * 100.0) / 100.0 : 0.0; }
}
