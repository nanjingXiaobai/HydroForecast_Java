package com.yr.wds.xinyidai.common.cev.flood.agentdata;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 雅砻江天然流量逐级累加计算。
 *
 * <p>每个预报对象的大区间流量代表它与上一个配置对象之间的区间来水；天然流量等于
 * 从两河口以上开始，沿配置顺序累计至当前电站的全部大区间流量。计算仅在同一模型、
 * 同一成果类型、同一时刻的数据之间进行，任一上游区间缺数时不按 0 补值。</p>
 */
public final class YalongNaturalFlowCalculator {

    public static final List<String> STATION_ORDER = Collections.unmodifiableList(Arrays.asList(
            "两河口", "孟底沟", "杨房沟", "卡拉", "锦西", "官地", "二滩", "若水"));

    private static final List<String> INTERVAL_ORDER = Collections.unmodifiableList(Arrays.asList(
            "两河口以上", "两河口-孟底沟", "孟底沟-杨房沟", "杨房沟-卡拉",
            "卡拉-锦西", "锦西-官地", "官地-二滩", "二滩-若水"));

    public static final List<String> BUSINESS_STATION_ORDER = Collections.unmodifiableList(Arrays.asList(
            "两河口", "杨房沟", "锦西", "官地", "二滩", "若水"));

    private YalongNaturalFlowCalculator() {
    }

    /**
     * @param intervalSeriesByStation 站点 -> 模型/成果唯一键 -> 毫秒时间戳 -> 大区间流量
     * @return 站点 -> 模型/成果唯一键 -> 毫秒时间戳 -> 累计天然流量
     */
    public static Map<String, Map<String, Map<Long, BigDecimal>>> calculate(
            Map<String, Map<String, Map<Long, BigDecimal>>> intervalSeriesByStation) {
        Map<String, Map<String, Map<Long, BigDecimal>>> result = new LinkedHashMap<>();
        Map<String, Map<Long, BigDecimal>> cumulative = new LinkedHashMap<>();

        for (int stationIndex = 0; stationIndex < STATION_ORDER.size(); stationIndex++) {
            String stationName = STATION_ORDER.get(stationIndex);
            Map<String, Map<Long, BigDecimal>> current = intervalSeriesByStation.get(stationName);
            if (current == null) {
                current = Collections.emptyMap();
            }

            if (stationIndex == 0) {
                cumulative = deepCopy(current);
            } else {
                Set<String> existingSeries = new LinkedHashSet<>(cumulative.keySet());
                for (String seriesKey : existingSeries) {
                    Map<Long, BigDecimal> currentValues = current.get(seriesKey);
                    if (currentValues == null) {
                        cumulative.remove(seriesKey);
                        continue;
                    }

                    Map<Long, BigDecimal> upstreamValues = cumulative.get(seriesKey);
                    Map<Long, BigDecimal> summedValues = new LinkedHashMap<>();
                    for (Map.Entry<Long, BigDecimal> entry : upstreamValues.entrySet()) {
                        BigDecimal currentValue = currentValues.get(entry.getKey());
                        if (currentValue != null) {
                            summedValues.put(entry.getKey(), entry.getValue().add(currentValue));
                        }
                    }
                    if (summedValues.isEmpty()) {
                        cumulative.remove(seriesKey);
                    } else {
                        cumulative.put(seriesKey, summedValues);
                    }
                }
            }

            result.put(stationName, deepCopy(cumulative));
        }
        return result;
    }

    public static List<String> intervalNamesThrough(String stationName) {
        int stationIndex = STATION_ORDER.indexOf(stationName);
        if (stationIndex < 0) {
            return Collections.emptyList();
        }
        return new ArrayList<>(INTERVAL_ORDER.subList(0, stationIndex + 1));
    }

    /**
     * 将配置中的局部区间流量合成为智能体使用的六个业务大区间流量。
     * 杨房沟、锦西之间各隔着一个中间预报对象，因此必须逐时刻相加；缺少任一分段时不按 0 补值。
     */
    public static Map<String, Map<String, Map<Long, BigDecimal>>> calculateBusinessIntervals(
            Map<String, Map<String, Map<Long, BigDecimal>>> intervalSeriesByStation) {
        Map<String, Map<String, Map<Long, BigDecimal>>> result = new LinkedHashMap<>();
        result.put("两河口", deepCopy(seriesOf(intervalSeriesByStation, "两河口")));
        result.put("杨房沟", sumMatchingSeries(
                seriesOf(intervalSeriesByStation, "孟底沟"),
                seriesOf(intervalSeriesByStation, "杨房沟")));
        result.put("锦西", sumMatchingSeries(
                seriesOf(intervalSeriesByStation, "卡拉"),
                seriesOf(intervalSeriesByStation, "锦西")));
        result.put("官地", deepCopy(seriesOf(intervalSeriesByStation, "官地")));
        result.put("二滩", deepCopy(seriesOf(intervalSeriesByStation, "二滩")));
        result.put("若水", deepCopy(seriesOf(intervalSeriesByStation, "若水")));
        return result;
    }

    /**
     * 计算两个特殊业务电站的大区间面雨量算术平均值。
     * 杨房沟=(孟底沟段+杨房沟段)/2，锦西=(卡拉段+锦西段)/2。
     */
    public static Map<String, Map<String, Map<Long, BigDecimal>>> calculateBusinessRainfallAverages(
            Map<String, Map<String, Map<Long, BigDecimal>>> rainfallSeriesByStation) {
        Map<String, Map<String, Map<Long, BigDecimal>>> result = new LinkedHashMap<>();
        result.put("杨房沟", averageMatchingSeries(
                seriesOf(rainfallSeriesByStation, "孟底沟"),
                seriesOf(rainfallSeriesByStation, "杨房沟")));
        result.put("锦西", averageMatchingSeries(
                seriesOf(rainfallSeriesByStation, "卡拉"),
                seriesOf(rainfallSeriesByStation, "锦西")));
        return result;
    }

    public static List<String> businessIntervalComponents(String stationName) {
        switch (stationName) {
            case "两河口":
                return Collections.singletonList("两河口以上");
            case "杨房沟":
                return Arrays.asList("两河口-孟底沟", "孟底沟-杨房沟");
            case "锦西":
                return Arrays.asList("杨房沟-卡拉", "卡拉-锦西");
            case "官地":
                return Collections.singletonList("锦西-官地");
            case "二滩":
                return Collections.singletonList("官地-二滩");
            case "若水":
                return Collections.singletonList("二滩-若水");
            default:
                return Collections.emptyList();
        }
    }

    public static String businessIntervalName(String stationName) {
        List<String> components = businessIntervalComponents(stationName);
        if (components.isEmpty()) {
            return stationName;
        }
        if (components.size() == 1) {
            return components.get(0).replace("-", "至");
        }
        String first = components.get(0);
        String last = components.get(components.size() - 1);
        return first.substring(0, first.indexOf('-'))
                + "至" + last.substring(last.lastIndexOf('-') + 1);
    }

    private static Map<String, Map<Long, BigDecimal>> seriesOf(
            Map<String, Map<String, Map<Long, BigDecimal>>> source,
            String stationName) {
        Map<String, Map<Long, BigDecimal>> series = source.get(stationName);
        return series == null ? Collections.emptyMap() : series;
    }

    private static Map<String, Map<Long, BigDecimal>> sumMatchingSeries(
            Map<String, Map<Long, BigDecimal>> upstream,
            Map<String, Map<Long, BigDecimal>> downstream) {
        Map<String, Map<Long, BigDecimal>> result = new LinkedHashMap<>();
        for (Map.Entry<String, Map<Long, BigDecimal>> seriesEntry : upstream.entrySet()) {
            Map<Long, BigDecimal> downstreamValues = downstream.get(seriesEntry.getKey());
            if (downstreamValues == null) {
                continue;
            }
            Map<Long, BigDecimal> summedValues = new LinkedHashMap<>();
            for (Map.Entry<Long, BigDecimal> valueEntry : seriesEntry.getValue().entrySet()) {
                BigDecimal downstreamValue = downstreamValues.get(valueEntry.getKey());
                if (downstreamValue != null) {
                    summedValues.put(valueEntry.getKey(), valueEntry.getValue().add(downstreamValue));
                }
            }
            if (!summedValues.isEmpty()) {
                result.put(seriesEntry.getKey(), summedValues);
            }
        }
        return result;
    }

    private static Map<String, Map<Long, BigDecimal>> averageMatchingSeries(
            Map<String, Map<Long, BigDecimal>> upstream,
            Map<String, Map<Long, BigDecimal>> downstream) {
        Map<String, Map<Long, BigDecimal>> summed = sumMatchingSeries(upstream, downstream);
        for (Map<Long, BigDecimal> values : summed.values()) {
            for (Map.Entry<Long, BigDecimal> entry : values.entrySet()) {
                entry.setValue(entry.getValue().divide(BigDecimal.valueOf(2L)));
            }
        }
        return summed;
    }

    private static Map<String, Map<Long, BigDecimal>> deepCopy(
            Map<String, Map<Long, BigDecimal>> source) {
        Map<String, Map<Long, BigDecimal>> copy = new LinkedHashMap<>();
        for (Map.Entry<String, Map<Long, BigDecimal>> entry : source.entrySet()) {
            copy.put(entry.getKey(), new LinkedHashMap<>(entry.getValue()));
        }
        return copy;
    }
}
