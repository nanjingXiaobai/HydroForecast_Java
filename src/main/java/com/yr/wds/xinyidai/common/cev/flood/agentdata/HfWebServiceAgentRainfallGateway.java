package com.yr.wds.xinyidai.common.cev.flood.agentdata;

import com.nari.slsd.hydro.backend.HFWebService;
import com.nari.slsd.hydro.backend.hf.model.SchemeModel.HFForeObj;
import com.nari.slsd.hydro.backend.hf.model.TopologyModel.HFSchRegion;
import com.nari.slsd.hydro.backend.hf.model.TopologyModel.HFSection;
import com.nari.slsd.hydro.backend.hf.model.window.HFWindowSpnParam;
import com.yr.wds.xinyidai.common.cev.flood.agentdata.AgentRainfallConfiguration.Target;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.math.BigDecimal;
import java.util.Collections;

/**
 * 完整复用原结果页面所用的 HFWebService 初始化和面雨量查询方法。
 * 供应商对象按 userName 保存运行态，因此整个调用链必须使用固定会话串行执行。
 */
@Component
public class HfWebServiceAgentRainfallGateway implements AgentSupplierRainfallGateway {
    private static final String USER_NAME = "agent-forecast-rainfall";
    private static final String REALTIME_MODE = "实时预报模式";
    private static final String FORECAST_PERIOD = "预报时段";
    private static final String FORWARD_TIME = "前延展示时段";
    private static final String TREND_VALUE = "倾向值";
    /** 当前生产日方案单次前延上限；更长历史范围分段复用同一供应商方法。 */
    private static final int DAILY_HISTORY_CHUNK_DAYS = 120;

    private final Object sessionLock = new Object();
    private final File windowFile;
    private final File schemeFile;
    private HFWebService supplier;

    public HfWebServiceAgentRainfallGateway(
            @Value("${agent.data.forecast-rain.window-file:${service.auto-forecast.window-file:conf/forecast/HFWindowConf.xml}}") String windowFile,
            @Value("${agent.data.forecast-rain.scheme-file:${service.auto-forecast.scheme-file:conf/forecast/HFSchemeConf.xml}}") String schemeFile) {
        this.windowFile = observedDataEnabledWindow(resolveFile(windowFile, "预报窗口配置"));
        this.schemeFile = resolveFile(schemeFile, "预报方案配置");
    }

    @Override
    public List<AgentSupplierRainfallPoint> query(int days, String schemeName,
                                                  Target target, String rainSourceName) {
        synchronized (sessionLock) {
            HFWebService service = supplier();
            Initialization initialization = initializeContext(service, days, schemeName,
                    target.getBasinName(), FORECAST_PERIOD, null);
            requireContains(service.getAllFutureRainSource(USER_NAME), rainSourceName, "未来降雨源");
            if (!service.readRainDataBySource(USER_NAME, target.getBasinName(), rainSourceName)) {
                throw new IllegalStateException("供应商读取未来降雨源失败：" + rainSourceName);
            }
            List<AgentSupplierRainfallPoint> points = target.isBasin()
                    ? basinPoints(service, initialization.modelScheme, target)
                    : regionPoints(service, initialization.modelScheme, target);
            return completeForecastWindow(points, initialization.forecastBegin,
                    days, schemeName);
        }
    }

    @Override
    public List<AgentSupplierRainfallPoint> queryHistorical(int days, String schemeName,
                                                             Target target) {
        synchronized (sessionLock) {
            HFWebService service = supplier();
            String modelScheme = initialize(service, days, schemeName,
                    target.getBasinName(), FORWARD_TIME);
            return target.isBasin()
                    ? historicalBasinPoints(service, modelScheme, target)
                    : historicalRegionPoints(service, modelScheme, target);
        }
    }

    @Override
    public List<AgentSupplierObservedPoint> queryHistoricalObserved(
            int days, String schemeName, AgentStationRow station, String indicator,
            Calendar beginTime, Calendar endTime) {
        synchronized (sessionLock) {
            HFWebService service = supplier();
            int remainingDays = days;
            Calendar chunkEnd = (Calendar) endTime.clone();
            TreeMap<Long, AgentSupplierObservedPoint> result =
                    new TreeMap<Long, AgentSupplierObservedPoint>();
            while (remainingDays > 0) {
                int chunkDays = "日".equals(schemeName)
                        ? Math.min(remainingDays, DAILY_HISTORY_CHUNK_DAYS)
                        : remainingDays;
                initialize(service, chunkDays, schemeName, station.getBasinName(),
                        FORWARD_TIME, chunkEnd);
                StationSection section = resolveStationSection(
                        service, schemeName, station.getBasinName(), station.getObjectName());
                List<Map<String, Object>> rows = service.getSecObservedListMap(
                        USER_NAME, station.getBasinName(), section.forecastObject,
                        section.sectionName);
                for (AgentSupplierObservedPoint point
                        : observedPoints(rows, indicator, beginTime, endTime)) {
                    result.put(point.getTime().getTimeInMillis(), point);
                }
                remainingDays -= chunkDays;
                chunkEnd.add(Calendar.DAY_OF_MONTH, -chunkDays);
            }
            return new ArrayList<AgentSupplierObservedPoint>(result.values());
        }
    }

    @Override
    public List<AgentSupplierRainfallPoint> queryHistoricalCascadeInterval(
            int days, String schemeName, String basinName,
            AgentCascadeRainfallRange range) {
        synchronized (sessionLock) {
            HFWebService service = supplier();
            // 供应商 getOutSecRainDataMap 会遍历本次初始化的全部预报对象，并假定每个对象
            // 在所选模型方案下都有出口断面。这里只初始化目标梯级区间实际涉及的对象，
            // 避免无关对象没有出口断面时让整次历史区间查询空指针。
            service.initialize(USER_NAME, windowFile, schemeFile);
            List<String> forecastObjects = cascadeForecastObjects(
                    service.getAllForeObjNameList(schemeName, basinName), range);
            String modelScheme = initializeContext(service, days, schemeName, basinName,
                    FORWARD_TIME, null, forecastObjects).modelScheme;
            List<Map<String, Object>> rows = service.getOutSecRainDataMap(
                    USER_NAME, modelScheme, 1, false, true);
            List<Map<Long, AgentSupplierRainfallPoint>> stationSeries =
                    new ArrayList<Map<Long, AgentSupplierRainfallPoint>>();
            Map<Calendar, Map<HFForeObj, Map<HFSchRegion, Double>>> regionRows = null;
            for (AgentCascadeRainfallRange.Station station : range.getComponentStations()) {
                Map<Long, AgentSupplierRainfallPoint> series = historicalOutSectionRainfall(rows, station);
                // 当前生产配置里锦东（锦屏二级）是官地对象下的中间断面“泸宁”，
                // getOutSecRainDataMap 不会返回中间断面，因此复用供应商已算好的对应区域成果。
                if (series.isEmpty() && "锦东".equals(station.getName())) {
                    if (regionRows == null) {
                        regionRows = service.getHisRegionRainMap(USER_NAME, modelScheme, 1);
                    }
                    series = historicalRegionRainfall(regionRows,
                            java.util.Arrays.asList("锦屏-泸宁", "泸宁区间"));
                }
                if (series.isEmpty()) {
                    throw new IllegalStateException("供应商未返回" + station.getName()
                            + "电站的历史面雨量；可识别名称：" + station.getAliases());
                }
                stationSeries.add(series);
            }
            return sumSameTimePoints(stationSeries);
        }
    }

    @Override
    public List<AgentSupplierRainfallPoint> queryCascadeInterval(
            int days, String schemeName, String basinName,
            AgentCascadeRainfallRange range, String rainSourceName) {
        synchronized (sessionLock) {
            HFWebService service = supplier();
            Initialization initialization = initializeContext(service, days, schemeName,
                    basinName, FORECAST_PERIOD, null);
            requireContains(service.getAllFutureRainSource(USER_NAME), rainSourceName, "未来降雨源");
            if (!service.readRainDataBySource(USER_NAME, basinName, rainSourceName)) {
                throw new IllegalStateException("供应商读取未来降雨源失败：" + rainSourceName);
            }
            // 与页面 flood_achievement_display 一致：先计算，再读取断面成果中的 rain 序列。
            service.forecast(USER_NAME, false);
            List<Map<Long, AgentSupplierRainfallPoint>> stationSeries =
                    new ArrayList<Map<Long, AgentSupplierRainfallPoint>>();
            for (AgentCascadeRainfallRange.Station station : range.getComponentStations()) {
                StationSection resolved = resolveStationSection(
                        service, schemeName, basinName, station);
                stationSeries.add(singleStationRainfall(
                        service, basinName, resolved, initialization.modelScheme));
            }
            return completeForecastWindow(sumSameTimePoints(stationSeries),
                    initialization.forecastBegin, days, schemeName);
        }
    }

    private String initialize(HFWebService service, int days, String schemeName,
                              String basinName, String periodKey) {
        return initialize(service, days, schemeName, basinName, periodKey, null);
    }

    private String initialize(HFWebService service, int days, String schemeName,
                              String basinName, String periodKey,
                              Calendar requestedForecastBegin) {
        return initializeContext(service, days, schemeName, basinName, periodKey,
                requestedForecastBegin).modelScheme;
    }

    private Initialization initializeContext(HFWebService service, int days, String schemeName,
                                             String basinName, String periodKey,
                                             Calendar requestedForecastBegin) {
        return initializeContext(service, days, schemeName, basinName, periodKey,
                requestedForecastBegin, null);
    }

    private Initialization initializeContext(HFWebService service, int days, String schemeName,
                                             String basinName, String periodKey,
                                             Calendar requestedForecastBegin,
                                             List<String> selectedForecastObjects) {
        service.initialize(USER_NAME, windowFile, schemeFile);
        requireContains(service.getAllSchemeNameList(), schemeName, "方案类型");
        requireContains(service.getAllBasinNameList(schemeName), basinName, "流域");
        List<String> modes = service.getAllForeModelList();
        String mode = modes.contains(REALTIME_MODE) ? REALTIME_MODE : first(modes, "预报模式");
        List<String> forecastObjects = service.getAllForeObjNameList(
                schemeName, basinName);
        if (forecastObjects == null || forecastObjects.isEmpty()) {
            throw new IllegalStateException("供应商未返回可用预报对象：" + basinName);
        }
        if (selectedForecastObjects != null) {
            for (String selected : selectedForecastObjects) {
                requireContains(forecastObjects, selected, "预报对象");
            }
            forecastObjects = new ArrayList<String>(selectedForecastObjects);
        }
        Calendar beginTime = requestedForecastBegin == null
                ? service.getForecastBTime(USER_NAME, schemeName)
                : alignSupplierEnd(service, schemeName, requestedForecastBegin);
        if (beginTime == null) throw new IllegalStateException("供应商未返回默认起报时间");
        if (!service.initReadConditions(USER_NAME, schemeName, mode, beginTime,
                basinName, forecastObjects)) {
            throw new IllegalStateException("供应商初始化读取条件失败");
        }
        // 供应商在 initReadConditions 中创建 HFRunConSet；必须在此之后设置时段，
        // 否则 HydroForecastObj.setForecastSpan/setShowHisSpan 会直接空指针。
        int period = "小时".equals(schemeName) ? days * 24 : days;
        setTimePeriod(service, schemeName, periodKey, period);
        Map<String, Object> readResult = service.readData(USER_NAME);
        if (readResult == null) throw new IllegalStateException("供应商读取预报数据失败");
        return new Initialization(firstKey(service.getAllModelNameList(USER_NAME), "模型方案"),
                beginTime);
    }

    private List<String> cascadeForecastObjects(List<String> available,
                                                AgentCascadeRainfallRange range) {
        if (available == null || available.isEmpty()) {
            throw new IllegalStateException("供应商未返回雅砻江梯级预报对象");
        }
        java.util.LinkedHashSet<String> selected = new java.util.LinkedHashSet<String>();
        for (AgentCascadeRainfallRange.Station station : range.getComponentStations()) {
            String matched = null;
            for (String alias : station.getAliases()) {
                if (available.contains(alias)) {
                    matched = alias;
                    break;
                }
            }
            // 锦东（锦屏二级）在生产方案中是“官地”预报对象下的中间断面“泸宁”。
            if (matched == null && "锦东".equals(station.getName())
                    && available.contains("官地")) {
                matched = "官地";
            }
            if (matched == null) {
                throw new IllegalArgumentException("供应商方案中找不到" + station.getName()
                        + "对应的预报对象；可识别名称：" + station.getAliases()
                        + "；可用预报对象：" + available);
            }
            selected.add(matched);
        }
        return new ArrayList<String>(selected);
    }

    private List<AgentSupplierRainfallPoint> futureOnly(
            List<AgentSupplierRainfallPoint> points, Calendar forecastBegin) {
        if (points == null || points.isEmpty()) return Collections.emptyList();
        TreeMap<Long, AgentSupplierRainfallPoint> result =
                new TreeMap<Long, AgentSupplierRainfallPoint>();
        long beginMillis = forecastBegin.getTimeInMillis();
        for (AgentSupplierRainfallPoint point : points) {
            if (point == null || point.getTime() == null) continue;
            Calendar time = point.getTime();
            if (time.getTimeInMillis() < beginMillis) continue;
            result.put(time.getTimeInMillis(), point);
        }
        return new ArrayList<AgentSupplierRainfallPoint>(result.values());
    }

    /**
     * 固定10天雨源用于更长的日方案查询时，只补齐雨源结束后的尾部日期，值为0。
     * 不填补内部缺测，也不把供应商完全无返回解释成“无雨”。
     */
    static List<AgentSupplierRainfallPoint> completeForecastWindow(
            List<AgentSupplierRainfallPoint> points, Calendar forecastBegin,
            int days, String schemeName) {
        if (points == null || points.isEmpty()) return Collections.emptyList();
        Calendar forecastEnd = (Calendar) forecastBegin.clone();
        forecastEnd.add(Calendar.DAY_OF_MONTH, days);
        TreeMap<Long, AgentSupplierRainfallPoint> result =
                new TreeMap<Long, AgentSupplierRainfallPoint>();
        for (AgentSupplierRainfallPoint point : points) {
            if (point == null || point.getTime() == null) continue;
            Calendar time = point.getTime();
            if (time.before(forecastBegin) || !time.before(forecastEnd)) continue;
            result.put(time.getTimeInMillis(), point);
        }
        if (!"日".equals(schemeName) || days <= 10 || result.isEmpty()) {
            return new ArrayList<AgentSupplierRainfallPoint>(result.values());
        }
        Calendar next = result.lastEntry().getValue().getTime();
        next.add(Calendar.DAY_OF_MONTH, 1);
        while (next.before(forecastEnd)) {
            result.put(next.getTimeInMillis(), new AgentSupplierRainfallPoint(next, 0D));
            next = (Calendar) next.clone();
            next.add(Calendar.DAY_OF_MONTH, 1);
        }
        return new ArrayList<AgentSupplierRainfallPoint>(result.values());
    }

    private Calendar alignSupplierEnd(HFWebService service, String schemeName,
                                      Calendar requestedEnd) {
        Calendar aligned = requestedEnd == null
                ? Calendar.getInstance() : (Calendar) requestedEnd.clone();
        Calendar configured = service.getForecastBTime(USER_NAME, schemeName);
        if ("日".equals(schemeName) && configured != null) {
            aligned.set(Calendar.HOUR_OF_DAY, configured.get(Calendar.HOUR_OF_DAY));
            if (aligned.after(requestedEnd)) aligned.add(Calendar.DAY_OF_MONTH, -1);
        }
        aligned.set(Calendar.MINUTE, 0);
        aligned.set(Calendar.SECOND, 0);
        aligned.set(Calendar.MILLISECOND, 0);
        return aligned;
    }

    private StationSection resolveStationSection(HFWebService service, String schemeName,
                                                  String basinName,
                                                  AgentCascadeRainfallRange.Station station) {
        List<String> forecastObjects = service.getAllForeObjNameList(schemeName, basinName);
        for (String alias : station.getAliases()) {
            for (String forecastObject : forecastObjects) {
                List<HFSection> sections = sectionsByForecastObject(
                        schemeName, basinName, forecastObject);
                if (sections == null) continue;
                for (HFSection section : sections) {
                    if (section != null && alias.equals(section.getName())) {
                        return new StationSection(forecastObject, section.getName(),
                                section.getSecClsType() != null
                                        && "firstSection".equals(section.getSecClsType().name()));
                    }
                }
            }
        }
        throw new IllegalArgumentException("供应商方案中找不到" + station.getName()
                + "电站对应断面；可识别名称：" + station.getAliases());
    }

    private StationSection resolveStationSection(HFWebService service, String schemeName,
                                                  String basinName, String stationName) {
        List<String> forecastObjects = service.getAllForeObjNameList(schemeName, basinName);
        List<StationSection> candidates = new ArrayList<StationSection>();
        List<String> sectionNames = new ArrayList<String>();
        for (String forecastObject : forecastObjects) {
            List<HFSection> sections = sectionsByForecastObject(
                    schemeName, basinName, forecastObject);
            if (sections == null) continue;
            for (HFSection section : sections) {
                if (section == null || section.getName() == null) continue;
                StationSection candidate = new StationSection(forecastObject,
                        section.getName(), section.getSecClsType() != null
                        && "firstSection".equals(section.getSecClsType().name()));
                if (stationName.equals(section.getName())) return candidate;
                candidates.add(candidate);
                sectionNames.add(section.getName());
            }
        }
        String resolved = AgentConfigurationNameMatcher.resolve(stationName,
                sectionNames, "供应商断面", "电站", "水库", "断面", "站");
        if (resolved != null) {
            for (StationSection candidate : candidates) {
                if (resolved.equals(candidate.sectionName)) return candidate;
            }
        }
        throw new IllegalArgumentException("供应商" + schemeName + "方案中找不到电站断面："
                + stationName + "；可用断面：" + sectionNames);
    }

    private List<AgentSupplierObservedPoint> observedPoints(
            List<Map<String, Object>> rows, String indicator,
            Calendar beginTime, Calendar endTime) {
        List<Map<String, Object>> flowRows = new ArrayList<Map<String, Object>>();
        Map<String, Object> waterRow = null;
        if (rows != null) {
            for (Map<String, Object> row : rows) {
                if (row == null) continue;
                String type = String.valueOf(row.get("type"));
                if ("water".equalsIgnoreCase(type)) waterRow = row;
                else if ("flow".equalsIgnoreCase(type)) flowRows.add(row);
            }
        }
        Map<String, Object> selected;
        if ("水位".equals(indicator)) {
            selected = waterRow;
        } else if ("出库流量".equals(indicator)) {
            selected = namedOutflow(flowRows);
            if (selected == null && flowRows.size() > 1) selected = flowRows.get(1);
        } else {
            selected = namedInflow(flowRows);
            if (selected == null && !flowRows.isEmpty()) selected = flowRows.get(0);
        }
        if (selected == null || !(selected.get("data") instanceof Map)) {
            return Collections.emptyList();
        }
        TreeMap<Long, AgentSupplierObservedPoint> points =
                new TreeMap<Long, AgentSupplierObservedPoint>();
        for (Map.Entry<?, ?> entry : ((Map<?, ?>) selected.get("data")).entrySet()) {
            Calendar time = calendar(entry.getKey());
            Double raw = number(entry.getValue());
            if (time == null || raw == null || time.before(beginTime) || time.after(endTime)) continue;
            points.put(time.getTimeInMillis(), new AgentSupplierObservedPoint(time, raw));
        }
        return new ArrayList<AgentSupplierObservedPoint>(points.values());
    }

    private Map<String, Object> namedOutflow(List<Map<String, Object>> rows) {
        for (Map<String, Object> row : rows) {
            String name = String.valueOf(row.get("name")) + String.valueOf(row.get("showName"));
            if (name.contains("出")) return row;
        }
        return null;
    }

    private Map<String, Object> namedInflow(List<Map<String, Object>> rows) {
        for (Map<String, Object> row : rows) {
            String name = String.valueOf(row.get("name")) + String.valueOf(row.get("showName"));
            if (!name.contains("出")) return row;
        }
        return null;
    }

    /** 包装供应商静态配置读取，便于隔离测试且不改变生产调用。 */
    protected List<HFSection> sectionsByForecastObject(String schemeName, String basinName,
                                                        String forecastObject) {
        return HFWebService.getAllSectionByForeObj(schemeName, basinName, forecastObject);
    }

    private Map<Long, AgentSupplierRainfallPoint> singleStationRainfall(
            HFWebService service, String basinName, StationSection station,
            String preferredModelScheme) {
        Map<String, Map<String, Map<String, Object>>> result = service.getSecForecastListMap(
                USER_NAME, basinName, station.forecastObject, station.sectionName,
                station.firstSection, Collections.singletonList(1));
        if (result == null || result.isEmpty()) return Collections.emptyMap();
        Map<String, Map<String, Object>> series = result.get(preferredModelScheme);
        if (series == null) series = result.values().iterator().next();
        TreeMap<Long, AgentSupplierRainfallPoint> points =
                new TreeMap<Long, AgentSupplierRainfallPoint>();
        for (Map<String, Object> value : series.values()) {
            if (value == null || !"rain".equalsIgnoreCase(String.valueOf(value.get("type")))) continue;
            Object rawData = value.get("data");
            if (!(rawData instanceof Map)) continue;
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) rawData).entrySet()) {
                Calendar time = calendar(entry.getKey());
                Double rain = number(entry.getValue());
                if (time != null && rain != null) {
                    points.put(time.getTimeInMillis(), new AgentSupplierRainfallPoint(time, rain));
                }
            }
            if (!points.isEmpty()) break;
        }
        return points;
    }

    private List<AgentSupplierRainfallPoint> sumSameTimePoints(
            List<Map<Long, AgentSupplierRainfallPoint>> stationSeries) {
        if (stationSeries.isEmpty()) return Collections.emptyList();
        TreeMap<Long, AgentSupplierRainfallPoint> sum =
                new TreeMap<Long, AgentSupplierRainfallPoint>(stationSeries.get(0));
        for (int i = 1; i < stationSeries.size(); i++) {
            Map<Long, AgentSupplierRainfallPoint> current = stationSeries.get(i);
            for (java.util.Iterator<Map.Entry<Long, AgentSupplierRainfallPoint>> iterator =
                    sum.entrySet().iterator(); iterator.hasNext();) {
                Map.Entry<Long, AgentSupplierRainfallPoint> entry = iterator.next();
                AgentSupplierRainfallPoint point = current.get(entry.getKey());
                if (point == null) {
                    iterator.remove();
                } else {
                    double value = BigDecimal.valueOf(entry.getValue().getValue())
                            .add(BigDecimal.valueOf(point.getValue())).doubleValue();
                    entry.setValue(new AgentSupplierRainfallPoint(
                            entry.getValue().getTime(), value));
                }
            }
        }
        return new ArrayList<AgentSupplierRainfallPoint>(sum.values());
    }

    private Map<Long, AgentSupplierRainfallPoint> historicalOutSectionRainfall(
            List<Map<String, Object>> rows, AgentCascadeRainfallRange.Station station) {
        TreeMap<Long, AgentSupplierRainfallPoint> points =
                new TreeMap<Long, AgentSupplierRainfallPoint>();
        if (rows == null) return points;
        for (Map<String, Object> row : rows) {
            if (row == null || !matchesStation(row, station)) continue;
            Calendar time = calendar(row.get("time"));
            Double value = number(row.get("v"));
            if (time != null && value != null) {
                points.put(time.getTimeInMillis(), new AgentSupplierRainfallPoint(time, value));
            }
        }
        return points;
    }

    private boolean matchesStation(Map<String, Object> row,
                                   AgentCascadeRainfallRange.Station station) {
        String sectionName = String.valueOf(row.get("name"));
        String forecastObject = String.valueOf(row.get("foreObj"));
        for (String alias : station.getAliases()) {
            if (alias.equals(sectionName) || alias.equals(forecastObject)) return true;
        }
        return false;
    }

    private Map<Long, AgentSupplierRainfallPoint> historicalRegionRainfall(
            Map<Calendar, Map<HFForeObj, Map<HFSchRegion, Double>>> rows,
            List<String> regionNames) {
        TreeMap<Long, AgentSupplierRainfallPoint> points =
                new TreeMap<Long, AgentSupplierRainfallPoint>();
        if (rows == null) return points;
        for (Map.Entry<Calendar, Map<HFForeObj, Map<HFSchRegion, Double>>> timeEntry
                : rows.entrySet()) {
            if (timeEntry.getKey() == null || timeEntry.getValue() == null) continue;
            boolean found = false;
            for (Map<HFSchRegion, Double> regions : timeEntry.getValue().values()) {
                if (regions == null) continue;
                for (Map.Entry<HFSchRegion, Double> regionEntry : regions.entrySet()) {
                    HFSchRegion region = regionEntry.getKey();
                    if (region == null || !regionNames.contains(region.getName())) continue;
                    if (regionEntry.getValue() != null) {
                        Calendar time = timeEntry.getKey();
                        points.put(time.getTimeInMillis(), new AgentSupplierRainfallPoint(
                                time, regionEntry.getValue()));
                        found = true;
                    }
                    break;
                }
                if (found) break;
            }
        }
        return points;
    }

    private static final class StationSection {
        private final String forecastObject;
        private final String sectionName;
        private final boolean firstSection;

        private StationSection(String forecastObject, String sectionName, boolean firstSection) {
            this.forecastObject = forecastObject;
            this.sectionName = sectionName;
            this.firstSection = firstSection;
        }
    }

    private static final class Initialization {
        private final String modelScheme;
        private final Calendar forecastBegin;

        private Initialization(String modelScheme, Calendar forecastBegin) {
            this.modelScheme = modelScheme;
            this.forecastBegin = (Calendar) forecastBegin.clone();
        }
    }

    private void setTimePeriod(HFWebService service, String schemeName,
                               String periodKey, int period) {
        Map<String, HFWindowSpnParam> settings = service.getTimePeriodValueMap(USER_NAME, schemeName);
        if (settings == null || settings.isEmpty()) {
            throw new IllegalStateException("供应商未返回" + schemeName + "方案的时间设置");
        }
        HFWindowSpnParam configured = settings.get(periodKey);
        if (configured == null) {
            throw new IllegalStateException("供应商时间设置缺少“" + periodKey + "”：" + settings.keySet());
        }
        int step = Math.max(1, configured.getStep());
        if (period < configured.getMinvalue() || period > configured.getMaxvalue()
                || (period - configured.getMinvalue()) % step != 0) {
            throw new IllegalArgumentException(schemeName + "方案的" + periodKey + period
                    + "不符合供应商配置，允许范围" + configured.getMinvalue() + "到"
                    + configured.getMaxvalue() + "，步长" + step);
        }
        Map<String, HFWindowSpnParam> updated = new LinkedHashMap<String, HFWindowSpnParam>();
        for (Map.Entry<String, HFWindowSpnParam> entry : settings.entrySet()) {
            HFWindowSpnParam copy = entry.getValue().copyNew();
            if (periodKey.equals(entry.getKey())) copy.setValue(period);
            updated.put(entry.getKey(), copy);
        }
        if (!service.setTimePeriods(USER_NAME, schemeName, updated)) {
            throw new IllegalStateException("供应商设置" + periodKey + "失败：" + period);
        }
        HFWindowSpnParam verified = service.getTimePeriodValueMap(USER_NAME, schemeName)
                .get(periodKey);
        if (verified == null || verified.getValue() != period) {
            throw new IllegalStateException("供应商" + periodKey + "设置未生效：" + period);
        }
    }

    private List<AgentSupplierRainfallPoint> historicalBasinPoints(HFWebService service,
                                                                   String modelScheme,
                                                                   Target target) {
        List<Map<String, Object>> rows = service.getBasinRainDataList(
                USER_NAME, modelScheme, 1, false, true);
        TreeMap<Long, AgentSupplierRainfallPoint> points = new TreeMap<Long, AgentSupplierRainfallPoint>();
        if (rows != null) {
            for (Map<String, Object> row : rows) {
                if (row == null || !target.getName().equals(String.valueOf(row.get("name")))) continue;
                Calendar time = calendar(row.get("time"));
                Double value = number(row.get("v"));
                if (time != null && value != null) {
                    points.put(time.getTimeInMillis(), new AgentSupplierRainfallPoint(time, value));
                }
            }
        }
        return new ArrayList<AgentSupplierRainfallPoint>(points.values());
    }

    private List<AgentSupplierRainfallPoint> historicalRegionPoints(HFWebService service,
                                                                    String modelScheme,
                                                                    Target target) {
        Map<Calendar, Map<HFForeObj, Map<HFSchRegion, Double>>> rows =
                service.getHisRegionRainMap(USER_NAME, modelScheme, 1);
        TreeMap<Long, AgentSupplierRainfallPoint> points = new TreeMap<Long, AgentSupplierRainfallPoint>();
        if (rows != null) {
            for (Map.Entry<Calendar, Map<HFForeObj, Map<HFSchRegion, Double>>> timeEntry
                    : rows.entrySet()) {
                Calendar time = timeEntry.getKey();
                if (time == null || timeEntry.getValue() == null) continue;
                boolean found = false;
                for (Map<HFSchRegion, Double> regions : timeEntry.getValue().values()) {
                    if (regions == null) continue;
                    for (Map.Entry<HFSchRegion, Double> regionEntry : regions.entrySet()) {
                        HFSchRegion region = regionEntry.getKey();
                        if (region == null || !target.getName().equals(region.getName())) continue;
                        if (regionEntry.getValue() != null) {
                            points.put(time.getTimeInMillis(), new AgentSupplierRainfallPoint(
                                    time, regionEntry.getValue()));
                            found = true;
                        }
                        break;
                    }
                    if (found) break;
                }
            }
        }
        return new ArrayList<AgentSupplierRainfallPoint>(points.values());
    }

    private List<AgentSupplierRainfallPoint> basinPoints(HFWebService service,
                                                         String modelScheme, Target target) {
        List<Map<String, Object>> rows = service.getBasinRainDataList(
                USER_NAME, modelScheme, 1, false, false);
        TreeMap<Long, AgentSupplierRainfallPoint> points = new TreeMap<Long, AgentSupplierRainfallPoint>();
        if (rows != null) {
            for (Map<String, Object> row : rows) {
                if (!target.getName().equals(String.valueOf(row.get("name")))) continue;
                Calendar time = calendar(row.get("time"));
                Double value = number(row.get(TREND_VALUE));
                if (time != null && value != null) {
                    points.put(time.getTimeInMillis(), new AgentSupplierRainfallPoint(time, value));
                }
            }
        }
        return new ArrayList<AgentSupplierRainfallPoint>(points.values());
    }

    private List<AgentSupplierRainfallPoint> regionPoints(HFWebService service,
                                                          String modelScheme, Target target) {
        Map<Calendar, Map<HFForeObj, Map<HFSchRegion, Map<String, Double>>>> rows =
                service.getAllRegionForeRainMap(USER_NAME, modelScheme, 1, false);
        TreeMap<Long, AgentSupplierRainfallPoint> points = new TreeMap<Long, AgentSupplierRainfallPoint>();
        if (rows != null) {
            for (Map.Entry<Calendar, Map<HFForeObj, Map<HFSchRegion, Map<String, Double>>>> timeEntry
                    : rows.entrySet()) {
                Calendar time = timeEntry.getKey();
                if (time == null || timeEntry.getValue() == null) continue;
                boolean found = false;
                for (Map<HFSchRegion, Map<String, Double>> regions : timeEntry.getValue().values()) {
                    if (regions == null) continue;
                    for (Map.Entry<HFSchRegion, Map<String, Double>> regionEntry : regions.entrySet()) {
                        HFSchRegion region = regionEntry.getKey();
                        if (region == null || !target.getName().equals(region.getName())) continue;
                        Double value = regionEntry.getValue() == null
                                ? null : regionEntry.getValue().get(TREND_VALUE);
                        if (value != null) {
                            points.put(time.getTimeInMillis(),
                                    new AgentSupplierRainfallPoint(time, value));
                            found = true;
                        }
                        break;
                    }
                    if (found) break;
                }
            }
        }
        return new ArrayList<AgentSupplierRainfallPoint>(points.values());
    }

    private HFWebService supplier() {
        if (supplier == null) supplier = new HFWebService("zh", windowFile, schemeFile);
        return supplier;
    }

    private static File resolveFile(String path, String label) {
        File file = new File(path);
        if (!file.isAbsolute()) file = new File(System.getProperty("user.dir"), path);
        if (!file.isFile()) throw new IllegalStateException(label + "文件不存在：" + file.getPath());
        return file;
    }

    /**
     * getSecObservedListMap 会把窗口配置中的三个 isObserved 开关当成返回过滤条件。
     * 智能体明确查询实况数据，不能再受页面是否展示该曲线的开关影响，因此只为智能体
     * 专用供应商会话生成一份等价配置副本；不修改现场 HFWindowConf，也不影响页面会话。
     */
    static File observedDataEnabledWindow(File source) {
        try {
            String xml = new String(Files.readAllBytes(source.toPath()), StandardCharsets.UTF_8);
            String enabled = enableBooleanElement(xml, "isObservedInflow");
            enabled = enableBooleanElement(enabled, "isObservedOutflow");
            enabled = enableBooleanElement(enabled, "isObservedZ");
            if (xml.equals(enabled)) return source;
            File copy = File.createTempFile("agent-observed-window-", ".xml");
            Files.write(copy.toPath(), enabled.getBytes(StandardCharsets.UTF_8));
            copy.deleteOnExit();
            return copy;
        } catch (IOException ex) {
            throw new IllegalStateException("智能体实况窗口配置准备失败：" + ex.getMessage(), ex);
        }
    }

    private static String enableBooleanElement(String xml, String element) {
        return xml.replaceAll("(?i)(<" + element + "\\s*>\\s*)false(\\s*</" + element + "\\s*>)",
                "$1true$2");
    }

    private static void requireContains(List<String> values, String value, String label) {
        if (values == null || !values.contains(value)) {
            throw new IllegalArgumentException(label + "不在供应商可用配置中：" + value
                    + "；可用值：" + values);
        }
    }

    private static String first(List<String> values, String label) {
        if (values == null || values.isEmpty()) throw new IllegalStateException("供应商未返回可用" + label);
        return values.get(0);
    }

    private static String firstKey(Map<String, String> values, String label) {
        if (values == null || values.isEmpty()) throw new IllegalStateException("供应商未返回可用" + label);
        return values.keySet().iterator().next();
    }

    private static Calendar calendar(Object value) {
        return value instanceof Calendar ? (Calendar) value : null;
    }

    private static Double number(Object value) {
        if (value instanceof Number) return ((Number) value).doubleValue();
        if (value == null) return null;
        try {
            return Double.valueOf(value.toString());
        } catch (NumberFormatException ignored) {
            return null;
        }
    }
}
