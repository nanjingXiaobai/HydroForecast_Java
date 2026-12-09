package com.yr.wds.xinyidai.common.cev.flood.longtermpython;

import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.*;

/** Monthly linear interpolation; edges extend the nearest two observed points. */
final class MonthlyLinearFill {
    static Map<YearMonth, Double> fill(String label, Map<YearMonth, Double> source,
                                      YearMonth first, YearMonth endExclusive, List<String> warnings) {
        NavigableMap<YearMonth, Double> anchors = new TreeMap<>();
        source.forEach((month, value) -> {
            // Never use observations from the forecast month or its future.
            if (month.isBefore(endExclusive) && value != null && Double.isFinite(value)) anchors.put(month, value);
        });
        Map<YearMonth, Double> filled = new LinkedHashMap<>();
        List<String> interpolated = new ArrayList<>(), extrapolated = new ArrayList<>();
        for (YearMonth month = first; month.isBefore(endExclusive); month = month.plusMonths(1)) {
            Double original = anchors.get(month);
            if (original != null) { filled.put(month, original); continue; }
            if (anchors.size() < 2)
                throw new IllegalStateException(label + "缺少" + month + "，有效历史值不足2个，无法进行线性补值");
            Map.Entry<YearMonth, Double> left = anchors.lowerEntry(month), right = anchors.higherEntry(month);
            boolean edge = left == null || right == null;
            if (left == null) { left = anchors.firstEntry(); right = anchors.higherEntry(left.getKey()); }
            else if (right == null) { right = anchors.lastEntry(); left = anchors.lowerEntry(right.getKey()); }
            double ratio = (double) ChronoUnit.MONTHS.between(left.getKey(), month)
                    / ChronoUnit.MONTHS.between(left.getKey(), right.getKey());
            double value = left.getValue() + (right.getValue() - left.getValue()) * ratio;
            if (!Double.isFinite(value)) throw new IllegalStateException(label + "在" + month + "线性补值结果无效");
            filled.put(month, value);
            (edge ? extrapolated : interpolated).add(month.toString());
        }
        if (!interpolated.isEmpty()) warnings.add(label + "线性插值月份：" + String.join("、", interpolated));
        if (!extrapolated.isEmpty()) warnings.add(label + "首尾线性外推月份：" + String.join("、", extrapolated));
        return filled;
    }
}
