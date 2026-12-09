package com.yr.wds.xinyidai.common.cev.flood.shortForecast;

import com.nari.slsd.hydro.backend.hf.model.SchemeModel.HFForeObj;
import com.nari.slsd.hydro.backend.hf.model.TopologyModel.*;
import java.util.*;
import java.math.BigDecimal;
import java.math.RoundingMode;

/** 地图保留 regionId，按直属断面的拓扑范围汇总当前雨量，不改变模型计算状态。 */
final class WholeRegionMapRainfall {
    private WholeRegionMapRainfall() { }

    /** 将地图大区间的赋值展开成旧模型保存接口所需的小区间赋值。先校验全部数据，再写模型。 */
    static Map<String, List<Map<String, Object>>> expandEdits(
            Map<String, List<Map<String, Object>>> edits, List<HFForeObj> objects) {
        Map<String, HFSchRegion> regions = new LinkedHashMap<>();
        for (HFForeObj object : objects) {
            for (HFSchRegion region : object.getAllSubRegionVecRef()) {
                HFSchRegion previous = regions.putIfAbsent(region.getId(), region);
                if (previous != null && previous != region) {
                    throw new IllegalArgumentException("区间ID重复，无法确定修改范围：" + region.getId());
                }
            }
        }
        Map<String, List<Map<String, Object>>> result = new LinkedHashMap<>();
        Map<HFSchRegion, Map<HFSchRegion, Double>> scopes = new IdentityHashMap<>();
        for (Map.Entry<String, List<Map<String, Object>>> entry : edits.entrySet()) {
            for (Map<String, Object> edit : entry.getValue()) {
                Integer type = (Integer) edit.get("dataType");
                Double value = (Double) edit.get("v");
                if (type == null || type < 1 || type > 3 || value == null
                        || !Double.isFinite(value) || value < 0 || !(edit.get("time") instanceof Calendar)) {
                    throw new IllegalArgumentException("区间降雨修改的时间、数值或类型无效");
                }
                String id = entry.getKey();
                // 地图上限/下限列的 prop 分别为 regionId + 02 / 01。
                String suffix = type == 2 ? "02" : type == 3 ? "01" : "";
                if (!regions.containsKey(id) && !suffix.isEmpty() && id != null && id.endsWith(suffix)) {
                    id = id.substring(0, id.length() - suffix.length());
                }
                HFSchRegion target = regions.get(id);
                if (target == null || !isDisplayRegion(target)) {
                    throw new IllegalArgumentException("未找到可修改的大区间：" + entry.getKey());
                }
                Map<HFSchRegion, Double> scope = scopes.computeIfAbsent(target, WholeRegionMapRainfall::weights);
                if (scope.isEmpty()) throw new IllegalArgumentException("大区间没有有效面积：" + id);
                for (HFSchRegion component : scope.keySet()) {
                    List<Map<String, Object>> rows = result.computeIfAbsent(component.getId(), key -> new ArrayList<>());
                    Map<String, Object> previous = null;
                    for (Map<String, Object> row : rows) {
                        if (type.equals(row.get("dataType"))
                                && ((Calendar) row.get("time")).getTimeInMillis() == ((Calendar) edit.get("time")).getTimeInMillis()) {
                            previous = row;
                            break;
                        }
                    }
                    if (previous != null) {
                        if (Double.compare(value, (Double) previous.get("v")) != 0) {
                            throw new IllegalArgumentException("同一单元范围收到冲突的大区间降雨，请分开修改：" + component.getId());
                        }
                    } else {
                        Map<String, Object> copy = new LinkedHashMap<>(edit);
                        copy.put("time", ((Calendar) edit.get("time")).clone());
                        rows.add(copy);
                    }
                }
            }
        }
        if (result.isEmpty()) throw new IllegalArgumentException("没有可保存的大区间降雨数据");
        return result;
    }

    static Map<Calendar, Map<HFForeObj, Map<HFSchRegion, Double>>> history(
            Map<Calendar, Map<HFForeObj, Map<HFSchRegion, Double>>> source) {
        Map<Calendar, Map<HFForeObj, Map<HFSchRegion, Double>>> result = new LinkedHashMap<>();
        Map<HFSchRegion, Map<HFSchRegion, Double>> weights = new IdentityHashMap<>();
        for (Calendar time : new TreeSet<>(source.keySet())) {
            Map<HFForeObj, Map<HFSchRegion, Double>> objects = new LinkedHashMap<>();
            for (HFForeObj object : source.get(time).keySet()) {
                Map<HFSchRegion, Double> input = source.get(time).get(object);
                Map<HFSchRegion, Double> output = new LinkedHashMap<>();
                for (HFSchRegion region : input.keySet()) {
                    if (isDisplayRegion(region)) {
                        output.put(region, roundRainfall(average(weights.computeIfAbsent(region, WholeRegionMapRainfall::weights), input)));
                    }
                }
                if (!output.isEmpty()) objects.put(object, output);
            }
            result.put(time, objects);
        }
        return result;
    }

    static Map<Calendar, Map<HFForeObj, Map<HFSchRegion, Map<String, Double>>>> forecast(
            Map<Calendar, Map<HFForeObj, Map<HFSchRegion, Map<String, Double>>>> source) {
        Map<Calendar, Map<HFForeObj, Map<HFSchRegion, Map<String, Double>>>> result = new LinkedHashMap<>();
        Map<HFSchRegion, Map<HFSchRegion, Double>> weights = new IdentityHashMap<>();
        for (Calendar time : new TreeSet<>(source.keySet())) {
            Map<HFForeObj, Map<HFSchRegion, Map<String, Double>>> objects = new LinkedHashMap<>();
            for (HFForeObj object : source.get(time).keySet()) {
                Map<HFSchRegion, Map<String, Double>> input = source.get(time).get(object);
                Map<HFSchRegion, Map<String, Double>> output = new LinkedHashMap<>();
                Set<String> types = new LinkedHashSet<>();
                for (Map<String, Double> values : input.values()) types.addAll(values.keySet());
                for (HFSchRegion region : input.keySet()) {
                    if (!isDisplayRegion(region)) continue;
                    Map<String, Double> values = new LinkedHashMap<>();
                    for (String type : types) {
                        Map<HFSchRegion, Double> series = new IdentityHashMap<>();
                        for (HFSchRegion component : input.keySet()) series.put(component, input.get(component).get(type));
                        values.put(type, roundRainfall(average(weights.computeIfAbsent(region, WholeRegionMapRainfall::weights), series)));
                    }
                    output.put(region, values);
                }
                if (!output.isEmpty()) objects.put(object, output);
            }
            result.put(time, objects);
        }
        return result;
    }

    /** 仅在最终输出时四舍五入，保持数值类型及缺失值，不提前舍入参与加权的数据。 */
    static Double roundRainfall(Double value) {
        return value == null ? null : BigDecimal.valueOf(value).setScale(1, RoundingMode.HALF_UP).doubleValue();
    }

    /** 出口断面的区间直接展示，中间断面按大区间边界标志筛选；计算输入保持完整。 */
    static boolean isDisplayRegion(HFSchRegion region) {
        Object parent = region.getParent();
        return parent instanceof HFSchOutSection
                || (parent instanceof HFSchInterSection
                && ((HFSchInterSection) parent).isWholeRegionBoundary());
    }

    static Map<HFSchRegion, Double> weights(HFSchRegion target) {
        Set<HFSchRegion> regions = Collections.newSetFromMap(new IdentityHashMap<HFSchRegion, Boolean>());
        collect(target.getParent(), regions, Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>()));
        Map<HFSchRegion, Double> weights = new IdentityHashMap<>();
        for (HFSchRegion region : regions) {
            double area = 0;
            for (HFSchUnit unit : region.getSubSchUnitVecRef()) {
                double value = unit.getUnitArea();
                if (!Double.isFinite(value) || value < 0) throw new IllegalArgumentException("区间单元面积无效：" + region.getId());
                area += value;
            }
            if (!Double.isFinite(area)) throw new IllegalArgumentException("区间面积无效：" + region.getId());
            if (area > 0) weights.put(region, area);
        }
        return weights;
    }

    static Double average(Map<HFSchRegion, Double> weights, Map<HFSchRegion, Double> values) {
        double area = 0, total = 0;
        for (Map.Entry<HFSchRegion, Double> component : weights.entrySet()) {
            Double value = values.get(component.getKey());
            if (value == null || !Double.isFinite(value)) return null;
            area += component.getValue();
            total += value * component.getValue();
        }
        return area > 0 && Double.isFinite(total) ? total / area : null;
    }

    private static void collect(Object section, Set<HFSchRegion> regions, Set<Object> visited) {
        if (!visited.add(section)) throw new IllegalArgumentException("大区间拓扑存在循环或重复断面");
        List<HFSchInterSection> children;
        if (section instanceof HFSchOutSection) {
            HFSchOutSection current = (HFSchOutSection) section;
            regions.addAll(current.getSubSchRegVecRef());
            children = current.getSubSchIntSecVecRef();
        } else if (section instanceof HFSchInterSection) {
            HFSchInterSection current = (HFSchInterSection) section;
            regions.addAll(current.getSubSchRegVecRef());
            children = current.getSubSchIntSecVecRef();
        } else {
            throw new IllegalArgumentException("区间缺少直属计算断面，无法确定大区间范围");
        }
        for (HFSchInterSection child : children) {
            if (child.getbInvolveCalc() && !child.isWholeRegionBoundary()) collect(child, regions, visited);
        }
    }
}
