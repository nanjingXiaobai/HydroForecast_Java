package com.yr.wds.xinyidai.common.cev.flood.shortForecast;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.SimpleDateFormat;
import java.util.*;

/** 对框选范围内的数据补充雨峰时间及雨峰到洪峰的时差。 */
final class BrushRainfallStatistics {
    private BrushRainfallStatistics() { }

    static List<String> append(List<String> original,
            Map<String, Map<String, Map<Calendar, String>>> models, boolean simulation, Map<Calendar, String> observed) {
        List<String> result = new ArrayList<>();
        if (original == null) return result;
        String rainKey = simulation ? "m_WholeRegRP" : "m_WholeRegFPAvg";
        
        String currentModel = null;
        for (String line : original) {
            String matched = null;
            for (String model : models.keySet()) {
                if ((model + ":").equals(line) || (model + "：").equals(line)) { matched = model; break; }
            }
            if (matched != null) {
                if (currentModel != null) add(result, models.get(currentModel), rainKey, observed);
                currentModel = matched;
            }
            result.add(line);
        }
        if (currentModel != null) add(result, models.get(currentModel), rainKey, observed);
        return result;
    }

    private static void add(List<String> result, Map<String, Map<Calendar, String>> series,
                            String rainKey, Map<Calendar, String> observed) {
        Long rainTime = peakTime(series.get(rainKey), true);
        Long flowTime = peakTime(observed, false);
        SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
        format.setTimeZone(TimeZone.getTimeZone("Asia/Shanghai"));
        String peak = "--";
        if (flowTime != null) {
            for (Map.Entry<Calendar, String> entry : observed.entrySet()) {
                if (entry.getKey() != null && entry.getKey().getTimeInMillis() == flowTime) {
                    peak = BigDecimal.valueOf(Double.parseDouble(entry.getValue().trim()))
                            .stripTrailingZeros().toPlainString() + " m³/s";
                    break;
                }
            }
        }
        result.add("最大实测流量:" + peak);
        result.add("最大实测流量时间:" + (flowTime == null ? "--" : format.format(new Date(flowTime))));
        result.add("最大雨量时间:" + (rainTime == null ? "--" : format.format(new Date(rainTime))));
        String lag = "--";
        if (rainTime != null && flowTime != null) {
            lag = BigDecimal.valueOf(flowTime - rainTime).divide(BigDecimal.valueOf(3600000), 2,
                    RoundingMode.HALF_UP).stripTrailingZeros().toPlainString() + " 小时";
        }
        result.add("滞时:" + lag);
    }

    /** 并列峰值取最早时间；无正降雨时不伪造降雨峰值时间。 */
    static Long peakTime(Map<Calendar, String> values, boolean requirePositive) {
        if (values == null) return null;
        double maximum = requirePositive ? 0 : -1;
        Long time = null;
        for (Map.Entry<Calendar, String> entry : values.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null) continue;
            double value;
            try { value = Double.parseDouble(entry.getValue().trim()); }
            catch (NumberFormatException e) { continue; }
            if (!Double.isFinite(value) || value < 0 || (requirePositive && value == 0)) continue;
            long candidate = entry.getKey().getTimeInMillis();
            if (value > maximum || (value == maximum && (time == null || candidate < time))) {
                maximum = value; time = candidate;
            }
        }
        return time;
    }
}
