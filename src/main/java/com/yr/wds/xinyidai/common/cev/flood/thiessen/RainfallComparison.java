package com.yr.wds.xinyidai.common.cev.flood.thiessen;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.yr.wds.xinyidai.common.cev.flood.service.history.HistoryDataService;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;

final class RainfallComparison {
    private static final DateTimeFormatter FORMAT = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss")
            .withResolverStyle(java.time.format.ResolverStyle.STRICT);
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    static ObjectNode query(ThiessenCatalog catalog, ObjectNode result, String type, int span, int intervals, String endTime, boolean wujiangHistory) {
        if (!catalog.steps.getOrDefault(type, Collections.emptyList()).contains(span)) {
            throw new IllegalArgumentException("无效的雨量时段");
        }
        if (intervals <= 0 || (long) span * intervals > ("hour".equals(type) ? 8784 : 366))
            throw new IllegalArgumentException("累计时间范围无效或超过一年");
        span *= intervals;
        LocalDateTime end;
        try {
            end = LocalDateTime.parse(Objects.toString(endTime, ""), FORMAT);
        } catch (DateTimeException exception) {
            throw new IllegalArgumentException("截止时间格式错误");
        }
        if (end.getMinute() != 0 || end.getSecond() != 0) throw new IllegalArgumentException("请选择整点");
        ChronoUnit unit = "hour".equals(type) ? ChronoUnit.HOURS : ChronoUnit.DAYS;
        LocalDateTime start = end.minus(span - 1, unit);
        Map<String, String> ids = new LinkedHashMap<>();
        String area = catalog.areaPoints.get(result.get("regionId").asText());
        Map<String, Double> reference = wujiangHistory ? catalog.referenceWeights.getOrDefault(
                type + "/" + result.path("regionId").asText(), Collections.emptyMap()) : Collections.emptyMap();
        boolean hourly = "hour".equals(type);
        Set<String> stations = new LinkedHashSet<>(reference.keySet());
        for (JsonNode row : result.get("stations")) {
            if (row.get("weight").asDouble() > 0) stations.add(row.get("stationId").asText());
        }
        for (String id : stations) {
            String point = stationPoint(catalog, id, wujiangHistory && !hourly);
            if (point != null) ids.put(id, point);
        }
        Map<String, List<Map<String, Object>>> observations;
        if (wujiangHistory) {
            observations = WujiangRainReader.read(ids.values(), area, start, end, hourly);
            if (area != null) ids.put("area", area);
        } else {
            if (area != null) ids.put("area", area);
            observations = ids.isEmpty() ? Collections.emptyMap() : HistoryDataService.queryHistoryData(
                    new ArrayList<>(ids.values()), FORMAT.format(start), FORMAT.format(end), type);
        }
        Map<String, Double> totals = aggregate(ids, observations, start, span, unit);
        ObjectNode output = compare(result.get("stations"), totals).put("endTime", endTime).put("span", span).put("type", type);
        if (wujiangHistory) {
            output.put("regionPointId", area);
            output.put("stationTable", WujiangRainReader.table(hourly));
        }
        ArrayNode details = output.putArray("observations");
        for (String id : stations) {
            ObjectNode station = details.addObject().put("stationId", id).put("rainfall", totals.get(id));
            if (reference.containsKey(id)) station.put("configuredWeight", reference.get(id));
        }
        if (!reference.isEmpty()) output.put("configuredRainfall", configuredRainfall(reference, totals));
        return output;
    }

    static String stationPoint(ThiessenCatalog catalog, String id, boolean fullId) {
        if (fullId) return id;
        String point = catalog.stationPoints.get(id);
        if (point == null && id.matches("[0-9]+[.]M12000")) point = id.substring(0, id.indexOf('.'));
        return point;
    }

    static Double configuredRainfall(Map<String, Double> weights, Map<String, Double> totals) {
        if (weights.isEmpty()) return null;
        double sum = 0;
        for (Map.Entry<String, Double> e : weights.entrySet()) {
            Double v = totals.get(e.getKey());
            if (v == null || v < 0 || !Double.isFinite(v)) return null;
            sum += v * e.getValue();
        }
        return sum;
    }

    static Map<String, Double> aggregate(Map<String, String> ids, Map<String, List<Map<String, Object>>> observations,
                                         LocalDateTime start, int span, ChronoUnit unit) {
        Map<String, Double> totals = new HashMap<>();
        ids.forEach((id, point) -> {
            Map<LocalDateTime, Double> values = new HashMap<>();
            for (Map<String, Object> row : observations.getOrDefault(point, Collections.emptyList())) {
                LocalDateTime time = OffsetDateTime.parse(row.get("time").toString())
                        .atZoneSameInstant(ZONE).toLocalDateTime();
                Object raw = row.get("v");
                double value = raw instanceof Number ? ((Number) raw).doubleValue() : Double.NaN;
                values.merge(time, value, (a, b) -> a.equals(b) ? a : Double.NaN);
            }
            double total = 0;
            for (int i = 0; i < span; i++) {
                Double value = values.get(start.plus(i, unit));
                if (value == null || value < 0 || !Double.isFinite(value)) return;
                total += value;
            }
            totals.put(id, total);
        });
        return totals;
    }

    static ObjectNode compare(JsonNode stations, Map<String, Double> totals) {
        ObjectNode output = JsonNodeFactory.instance.objectNode();
        ArrayNode missing = output.putArray("missingStations");
        double weighted = 0;
        for (JsonNode station : stations) {
            double weight = station.get("weight").asDouble();
            if (weight == 0) continue;
            String id = station.get("stationId").asText();
            Double value = totals.get(id);
            if (value == null || value < 0 || !Double.isFinite(value)) {
                missing.addObject().put("id", id).put("name", station.get("stationName").asText());
            } else {
                weighted += value * weight;
            }
        }
        output.put("regionRainfall", totals.get("area"));
        if (missing.size() == 0) output.put("thiessenRainfall", weighted);
        else output.putNull("thiessenRainfall");
        return output;
    }
}
