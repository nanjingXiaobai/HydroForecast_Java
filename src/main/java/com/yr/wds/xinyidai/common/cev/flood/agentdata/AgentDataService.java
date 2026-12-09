package com.yr.wds.xinyidai.common.cev.flood.agentdata;

import com.yr.wds.xinyidai.common.cev.flood.agentdata.AgentRainfallConfiguration.Target;
import com.yr.wds.xinyidai.common.cev.flood.util.Message;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/** 根据 day/name/type 返回可直接绘制时序曲线的数据。 */
@Service
public class AgentDataService {
    private final InFlightQuery<Message> inFlight = new InFlightQuery<>();
    private static final int MAX_DAYS = 365;
    private static final String TIME_PATTERN = "yyyy-MM-dd HH:mm:ss";
    private final AgentDataRepository repository;
    private final AgentRainfallConfiguration rainfallConfiguration;
    private final AgentSupplierRainfallGateway supplierRainfallGateway;

    @Autowired
    public AgentDataService(AgentDataRepository repository,
                            AgentRainfallConfiguration rainfallConfiguration,
                            AgentSupplierRainfallGateway supplierRainfallGateway) {
        this.repository = repository;
        this.rainfallConfiguration = rainfallConfiguration;
        this.supplierRainfallGateway = supplierRainfallGateway;
    }

    /** 仅供不涉及面雨量的轻量测试保持原构造方式。 */
    AgentDataService(AgentDataRepository repository) {
        this(repository, null, null);
    }

    public Message query(Integer day, String name, String type) {
        return inFlight.run(() -> load(day, name, type), day, name, type);
    }

    private Message load(Integer day, String name, String type) {
        int days = validateDays(day);
        String stationName = requireText(name, "name（电站名称）不能为空");
        Indicator indicator = Indicator.resolve(type);
        if (indicator.isRainfall()) {
            return queryRainfall(days, stationName, type, indicator);
        }
        AgentStationRow station = resolveStation(stationName);

        Calendar end = Calendar.getInstance();
        Calendar begin = (Calendar) end.clone();
        begin.add(Calendar.DAY_OF_MONTH, -days);

        if (supplierRainfallGateway == null) {
            throw new IllegalStateException("历史实况供应商服务未初始化");
        }
        String schemeName = days <= 10 ? "小时" : "日";
        String selectedSensor = indicator.sensorCandidates(station).get(0);
        List<AgentSupplierObservedPoint> supplierPoints =
                supplierRainfallGateway.queryHistoricalObserved(
                        days, schemeName, station, indicator.label, begin, end);
        List<Point> points = observedPoints(supplierPoints, indicator, begin, end);

        Message response = new Message().ok(200, "success")
                .addData("query", queryInfo(days, stationName, indicator.label, begin, end))
                .addData("chartTitle", station.getObjectName() + "过去" + days
                        + "天" + indicator.label + "图")
                .addData("station", stationInfo(station))
                .addData("indicator", indicatorInfo(indicator, selectedSensor))
                .addData("chartSeries", chartSeries(indicator))
                .addData("chartData", chartData(points))
                .addData("points", pointData(points))
                .addData("summary", summary(points));
        if (points.isEmpty()) {
            response.addData("warning", "查询时段内暂无数据");
        }
        return response;
    }

    private Message queryRainfall(int days, String requestedName, String requestedType,
                                  Indicator indicator) {
        if (rainfallConfiguration == null || supplierRainfallGateway == null) {
            throw new IllegalStateException("历史面雨量供应商服务未初始化");
        }
        String schemeName = days <= 10 ? "小时" : "日";
        String schemeTimeType = days <= 10 ? "RSHour" : "RSDay";
        String supplierType = Indicator.isGenericRainfall(requestedType)
                ? "面雨量" : indicator.label;
        AgentCascadeRainfallRange cascadeRange = supportsCascadeInterval(requestedType)
                ? AgentCascadeRainfallRange.resolve(requestedName) : null;
        Target target = cascadeRange == null
                ? rainfallConfiguration.resolveSupplierTarget(
                        supplierType, requestedName, schemeTimeType)
                : null;
        Indicator effectiveIndicator = cascadeRange != null || !target.isBasin()
                ? Indicator.INTERVAL_RAIN : Indicator.BASIN_RAIN;
        List<AgentSupplierRainfallPoint> supplierPoints = cascadeRange == null
                ? supplierRainfallGateway.queryHistorical(days, schemeName, target)
                : supplierRainfallGateway.queryHistoricalCascadeInterval(
                        days, schemeName, "雅砻江流域", cascadeRange);
        List<Point> points = new ArrayList<Point>();
        if (supplierPoints != null) {
            for (AgentSupplierRainfallPoint supplierPoint : supplierPoints) {
                if (supplierPoint == null || supplierPoint.getTime() == null) continue;
                points.add(new Point(supplierPoint.getTime().getTime(),
                        supplierPoint.getValue(), "SUPPLIER"));
            }
        }
        Calendar end = Calendar.getInstance();
        Calendar begin = (Calendar) end.clone();
        begin.add(Calendar.DAY_OF_MONTH, -days);
        String resultName = cascadeRange == null ? target.getName() : cascadeRange.getName();
        AgentStationRow station = cascadeRange == null
                ? rainfallStation(target)
                : rainfallStation(resultName, "雅砻江流域");

        Message response = new Message().ok(200, "success")
                .addData("query", queryInfo(days, requestedName, effectiveIndicator.label, begin, end))
                .addData("chartTitle", resultName + "过去" + days
                        + "天" + effectiveIndicator.label + "图")
                .addData("station", stationInfo(station))
                .addData("indicator", indicatorInfo(effectiveIndicator, null))
                .addData("chartSeries", chartSeries(effectiveIndicator))
                .addData("chartData", chartData(points))
                .addData("points", pointData(points))
                .addData("summary", summary(points));
        if (points.isEmpty()) response.addData("warning", "查询时段内暂无数据");
        return response;
    }

    private AgentStationRow rainfallStation(Target target) {
        AgentStationRow station = new AgentStationRow();
        station.setObjectId(target.getObjectId());
        station.setObjectName(target.getName());
        station.setParentId(target.getBasinId());
        station.setBasinName(target.getBasinName());
        return station;
    }

    private AgentStationRow rainfallStation(String name, String basinName) {
        AgentStationRow station = new AgentStationRow();
        station.setObjectName(name);
        station.setBasinName(basinName);
        return station;
    }

    private List<Point> observedPoints(List<AgentSupplierObservedPoint> supplierPoints,
                                       Indicator indicator, Calendar begin, Calendar end) {
        TreeMap<Long, Point> result = new TreeMap<Long, Point>();
        if (supplierPoints == null) return new ArrayList<Point>();
        long beginMillis = begin.getTimeInMillis();
        long endMillis = end.getTimeInMillis();
        for (AgentSupplierObservedPoint supplierPoint : supplierPoints) {
            if (supplierPoint == null || supplierPoint.getTime() == null) continue;
            Calendar time = supplierPoint.getTime();
            long timeMillis = time.getTimeInMillis();
            if (timeMillis < beginMillis || timeMillis > endMillis) continue;
            result.put(timeMillis, new Point(time.getTime(),
                    supplierPoint.getValue(), "SUPPLIER"));
        }
        return new ArrayList<Point>(result.values());
    }

    private boolean supportsCascadeInterval(String type) {
        if (type == null) return false;
        String normalized = type.trim().replace("过去", "").replace("历史", "");
        return normalized.contains("雨量") && !normalized.contains("流域");
    }

    private int validateDays(Integer day) {
        if (day == null) throw new IllegalArgumentException("day（过去天数）不能为空");
        if (day < 1 || day > MAX_DAYS) {
            throw new IllegalArgumentException("day只允许1到" + MAX_DAYS + "之间的整数");
        }
        return day;
    }

    private AgentStationRow resolveStation(String name) {
        List<AgentStationRow> stations = repository.findStationByName(name);
        if (stations == null || stations.isEmpty()) {
            throw new IllegalArgumentException("未找到电站：" + name);
        }
        if (stations.size() > 1) {
            throw new IllegalArgumentException("电站名称不唯一，请使用系统中的完整电站名称：" + name);
        }
        AgentStationRow station = stations.get(0);
        if (isBlank(station.getObjectId())) {
            throw new IllegalStateException("电站未配置有效对象号：" + name);
        }
        return station;
    }

    private Map<String, Object> queryInfo(int day, String name, String type,
                                          Calendar begin, Calendar end) {
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("day", day);
        result.put("name", name);
        result.put("type", type);
        result.put("beginTime", format(begin.getTime()));
        result.put("endTime", format(end.getTime()));
        return result;
    }

    private Map<String, Object> stationInfo(AgentStationRow station) {
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("id", station.getObjectId());
        result.put("name", station.getObjectName());
        result.put("basinId", station.getParentId());
        result.put("basinName", station.getBasinName());
        return result;
    }

    private Map<String, Object> indicatorInfo(Indicator indicator, String sensorId) {
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("key", "value");
        result.put("name", indicator.label);
        result.put("unit", indicator.unit);
        result.put("sensorId", sensorId);
        return result;
    }

    private List<Map<String, Object>> chartSeries(Indicator indicator) {
        Map<String, Object> series = new LinkedHashMap<String, Object>();
        series.put("key", "value");
        series.put("name", indicator.label);
        series.put("unit", indicator.unit);
        series.put("type", "line");
        series.put("yAxis", "left");
        return Collections.singletonList(series);
    }

    private List<Map<String, Object>> chartData(List<Point> points) {
        List<Map<String, Object>> result = new ArrayList<Map<String, Object>>();
        for (Point point : points) {
            Map<String, Object> item = new LinkedHashMap<String, Object>();
            item.put("time", format(point.time));
            item.put("value", point.value);
            result.add(item);
        }
        return result;
    }

    private List<Map<String, Object>> pointData(List<Point> points) {
        List<Map<String, Object>> result = new ArrayList<Map<String, Object>>();
        for (Point point : points) {
            Map<String, Object> item = new LinkedHashMap<String, Object>();
            item.put("time", format(point.time));
            item.put("value", point.value);
            item.put("source", point.source);
            result.add(item);
        }
        return result;
    }

    private Map<String, Object> summary(List<Point> points) {
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("count", points.size());
        if (points.isEmpty()) {
            result.put("min", null);
            result.put("max", null);
            result.put("average", null);
            result.put("latest", null);
            return result;
        }
        double total = 0D;
        double min = Double.MAX_VALUE;
        double max = -Double.MAX_VALUE;
        for (Point point : points) {
            total += point.value;
            min = Math.min(min, point.value);
            max = Math.max(max, point.value);
        }
        Point latest = points.get(points.size() - 1);
        Map<String, Object> latestData = new LinkedHashMap<String, Object>();
        latestData.put("time", format(latest.time));
        latestData.put("value", latest.value);
        latestData.put("source", latest.source);
        result.put("min", min);
        result.put("max", max);
        result.put("average", total / points.size());
        result.put("latest", latestData);
        return result;
    }

    private String format(Date date) {
        return new SimpleDateFormat(TIME_PATTERN, Locale.CHINA).format(date);
    }

    private String requireText(String value, String message) {
        if (isBlank(value)) throw new IllegalArgumentException(message);
        return value.trim();
    }

    private boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }

    private static final class Point {
        private final Date time;
        private final Double value;
        private final String source;

        private Point(Date time, Double value, String source) {
            this.time = time;
            this.value = value;
            this.source = source;
        }
    }

    private enum Indicator {
        INFLOW("入库流量", "m³/s"),
        OUTFLOW("出库流量", "m³/s"),
        WATER_LEVEL("水位", "m"),
        INTERVAL_RAIN("区间面雨量", "mm"),
        BASIN_RAIN("流域面雨量", "mm");

        private final String label;
        private final String unit;

        Indicator(String label, String unit) {
            this.label = label;
            this.unit = unit;
        }

        private static Indicator resolve(String value) {
            if (value == null || value.trim().isEmpty()) {
                throw new IllegalArgumentException("type（指标类型）不能为空");
            }
            String normalized = value.trim().replace("实际", "").replace("实测", "");
            if (normalized.contains("流域") && normalized.contains("雨量")) normalized = "流域面雨量";
            else if (normalized.contains("区间") && normalized.contains("雨量")) normalized = "区间面雨量";
            else if ("面雨量".equals(normalized)) normalized = "区间面雨量";
            for (Indicator indicator : values()) {
                if (indicator.label.equals(normalized)) return indicator;
            }
            throw new IllegalArgumentException("不支持的type：" + value
                    + "；支持入库流量、出库流量、区间面雨量、流域面雨量、水位");
        }

        private static boolean isGenericRainfall(String value) {
            if (value == null) return false;
            String normalized = value.trim().replace("实际", "").replace("实测", "");
            return "面雨量".equals(normalized);
        }

        private List<String> sensorCandidates(AgentStationRow station) {
            String sensorId;
            if (this == INFLOW) sensorId = station.getInflowSensorId();
            else if (this == OUTFLOW) sensorId = station.getOutflowSensorId();
            else if (this == WATER_LEVEL) sensorId = station.getWaterLevelSensorId();
            else sensorId = station.getAreaRainfallSensorId();
            if (sensorId == null || sensorId.trim().isEmpty()) {
                throw new IllegalArgumentException("预报方案中未给" + station.getObjectName()
                        + "配置" + label + "数据源");
            }
            return Collections.singletonList(sensorId.trim());
        }

        private boolean isRainfall() {
            return this == INTERVAL_RAIN || this == BASIN_RAIN;
        }
    }
}
