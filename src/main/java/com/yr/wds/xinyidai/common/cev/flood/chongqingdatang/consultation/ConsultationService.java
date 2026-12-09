package com.yr.wds.xinyidai.common.cev.flood.chongqingdatang.consultation;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.nari.slsd.hydro.backend.HydroForecastObj;
import com.nari.slsd.hydro.backend.hf.model.SchemeModel.HFForeObj;
import com.yr.wds.xinyidai.common.cev.flood.shortForecast.FloodResults;
import com.yr.wds.xinyidai.common.cev.flood.util.Message;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import javax.annotation.PreDestroy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 将调度会商页面原本需要依次发起的供应商会话调用封装为两个聚合查询。
 *
 * <p>供应商组件按 userName 保存当前方案和降雨源，因此同一个 userName 的聚合调用必须串行。</p>
 */
@Service
public class ConsultationService {

    private static final Logger LOGGER = LoggerFactory.getLogger(ConsultationService.class);
    private static final int SUCCESS_CODE = 666;
    private static final int HYDROLOGY_SOURCE_WORKERS = 4;
    private static final Map<String, String> STATION_FORECAST_OBJECTS = stationForecastObjects();
    private static final Set<String> INTERVAL_FLOW_RESULT_TYPES = new LinkedHashSet<String>(Arrays.asList(
            "m_RegQCal", "m_RegFPAvgQCal", "m_RegFPMaxQCal", "m_RegFPMinQCal"));
    private static final List<RainfallLevel> DEFAULT_RAINFALL_LEVELS = Arrays.asList(
            new RainfallLevel("NO_RAIN", "无降水", null, 0D, true),
            new RainfallLevel("RAIN_0_5", "0-5mm", 0D, 5D, false),
            new RainfallLevel("RAIN_5_10", "5-10mm", 5D, 10D, false),
            new RainfallLevel("RAIN_10_25", "10-25mm", 10D, 25D, false),
            new RainfallLevel("RAIN_25_50", "25-50mm", 25D, 50D, false),
            new RainfallLevel("RAIN_50_100", "50-100mm", 50D, 100D, false),
            new RainfallLevel("RAIN_100_PLUS", ">100mm", 100D, null, false));

    private final ConcurrentHashMap<String, ReentrantLock> userLocks =
            new ConcurrentHashMap<String, ReentrantLock>();
    private final ExecutorService hydrologySourceExecutor = Executors.newFixedThreadPool(
            HYDROLOGY_SOURCE_WORKERS, new ThreadFactory() {
                private final AtomicInteger sequence = new AtomicInteger();

                @Override
                public Thread newThread(Runnable runnable) {
                    Thread thread = new Thread(runnable,
                            "cq-consultation-hydrology-" + sequence.incrementAndGet());
                    thread.setDaemon(true);
                    return thread;
                }
            });

    @PreDestroy
    public void destroy() {
        hydrologySourceExecutor.shutdownNow();
    }

    public Message basinRainfall(JSONObject params) {
        try {
            params = requestContext(params, "rainfall");
            String userName = required(params, "userName");
            ReentrantLock lock = lockFor(userName);
            lock.lock();
            try {
                initialize(params);
                return basinRainfallLocked(params);
            } finally {
                lock.unlock();
            }
        } catch (IllegalArgumentException e) {
            return new Message().error(400, e.getMessage());
        } catch (Exception e) {
            return new Message().error(500, "流域降雨预报查询失败：" + rootMessage(e));
        }
    }

    public Message stationHydrology(JSONObject params) {
        try {
            params = requestContext(params, "hydrology");
            List<StationDefinition> stations = stationDefinitions(params);
            prepareForecastObjects(params, stations);
            if (automatic(params) && Boolean.FALSE.equals(params.getBoolean("calculate"))) {
                throw new IllegalArgumentException("自动初始化后必须实时计算，calculate=false仅支持autoInitialize=false的已有会话");
            }
            String userName = required(params, "userName");
            ReentrantLock lock = lockFor(userName);
            if (!lock.tryLock()) {
                return busy("各电站水文预报");
            }
            long started = System.nanoTime();
            try {
                Message response = automatic(params)
                        ? stationHydrologyParallel(params, stations)
                        : stationHydrologySequential(params, stations);
                LOGGER.info("重庆大唐各电站水文预报完成，sourceCount={}，stationCount={}，elapsedMs={}",
                        sourceCount(params), stations.size(), elapsedMillis(started));
                return response;
            } finally {
                lock.unlock();
            }
        } catch (IllegalArgumentException e) {
            return new Message().error(400, e.getMessage());
        } catch (Exception e) {
            return new Message().error(500, "各电站水文预报结果查询失败：" + rootMessage(e));
        }
    }

    private Message basinRainfallLocked(JSONObject params) throws Exception {
        validateRainfallContext(params);
        List<SourceDefinition> sources = sourceDefinitions(params);
        List<Map<String, Object>> sourceResults = new ArrayList<Map<String, Object>>();

        for (SourceDefinition source : sources) {
            JSONObject sourceParams = copy(params);
            sourceParams.put("rainSourceName", source.name);

            Message unitRainfall = requireSuccess(
                    call("rain", sourceParams), "切换降雨源并查询单元面雨量", source.name);
            Message regionRainfall = requireSuccess(
                    call("region", sourceParams), "查询区间面雨量", source.name);

            JSONObject basinParams = copy(sourceParams);
            basinParams.put("hisOrForecast", false);
            Message basinRainfall = requireSuccess(
                    call("basin", basinParams), "查询流域面雨量", source.name);

            Map<String, Object> item = new LinkedHashMap<String, Object>();
            item.put("sourceName", source.name);
            item.put("sourceLabel", source.label);
            item.put("unitRainfall", unitRainfall.getData());
            item.put("regionRainfall", regionRainfall.getData());
            item.put("basinRainfall", basinRainfall.getData());
            item.put("stationRainfall", stationRainfall(sourceParams));
            item.put("rainfallStatistics", buildRainfallStatistics(regionRainfall.getData()));
            sourceResults.add(item);
        }

        Map<String, Object> context = context(params, sources);
        return new Message().ok(SUCCESS_CODE, "success")
                .addData("context", context)
                .addData("rainfallLevels", rainfallLevelDefinitions())
                .addData("sources", sourceResults);
    }

    private Message stationHydrologySequential(JSONObject params, List<StationDefinition> stations) throws Exception {
        initialize(params);
        return stationHydrologyLocked(params, stations);
    }

    /**
     * 自动模式为每个降雨源使用独立供应商会话。不同会话可并行计算，既避免切源串数据，
     * 又把固定的四源耗时由串行累加降为并行等待；初始化仍先顺序完成，避免共享拓扑缓存并发写入。
     */
    private Message stationHydrologyParallel(JSONObject params, List<StationDefinition> stations) throws Exception {
        String baseUserName = required(params, "userName");
        JSONObject firstSourceParams = copy(params);
        firstSourceParams.put("userName", baseUserName + "-source-0");
        initialize(firstSourceParams);
        copyResolvedInitializationContext(firstSourceParams, params);
        validateHydrologyContext(params);

        List<SourceDefinition> sources = sourceDefinitions(firstSourceParams);
        List<PreparedSource> preparedSources = new ArrayList<PreparedSource>();
        for (int i = 0; i < sources.size(); i++) {
            JSONObject sourceParams;
            if (i == 0) {
                sourceParams = firstSourceParams;
            } else {
                sourceParams = copy(params);
                sourceParams.put("userName", baseUserName + "-source-" + i);
                initialize(sourceParams);
            }
            preparedSources.add(new PreparedSource(sources.get(i), sourceParams));
        }

        List<String> forecastObjects = forecastObjects(params, stations);
        boolean calculate = !params.containsKey("calculate") || params.getBooleanValue("calculate");
        List<Callable<Map<String, Object>>> tasks = new ArrayList<Callable<Map<String, Object>>>();
        for (PreparedSource prepared : preparedSources) {
            tasks.add(() -> hydrologySourceResult(
                    prepared.params, prepared.source, stations, forecastObjects, calculate));
        }

        List<Future<Map<String, Object>>> futures = hydrologySourceExecutor.invokeAll(tasks);
        List<Map<String, Object>> sourceResults = new ArrayList<Map<String, Object>>();
        for (Future<Map<String, Object>> future : futures) {
            sourceResults.add(future.get());
        }
        return hydrologyResponse(params, sources, stations, forecastObjects, calculate, sourceResults);
    }

    private Message stationHydrologyLocked(JSONObject params, List<StationDefinition> stations) throws Exception {
        validateHydrologyContext(params);
        List<SourceDefinition> sources = sourceDefinitions(params);
        List<String> forecastObjects = forecastObjects(params, stations);
        boolean calculate = params.getBooleanValue("calculate");
        if (!params.containsKey("calculate")) {
            calculate = true;
        }

        List<Map<String, Object>> sourceResults = new ArrayList<Map<String, Object>>();
        for (SourceDefinition source : sources) {
            sourceResults.add(hydrologySourceResult(
                    params, source, stations, forecastObjects, calculate));
        }

        return hydrologyResponse(params, sources, stations, forecastObjects, calculate, sourceResults);
    }

    private Map<String, Object> hydrologySourceResult(JSONObject params, SourceDefinition source,
                                                       List<StationDefinition> stations,
                                                       List<String> forecastObjects,
                                                       boolean calculate) throws Exception {
        long started = System.nanoTime();
        JSONObject sourceParams = copy(params);
        sourceParams.put("rainSourceName", source.name);
        requireSuccess(call(automatic(params) ? "freshHydrologyRain" : "rain", sourceParams), "切换降雨源", source.name);
        Map<String, Object> regionRainfall = requireSuccess(
                call("region", sourceParams), "查询区间预报面雨量", source.name).getData();

        Object calculation = null;
        if (calculate) {
            JSONObject calculationParams = copy(sourceParams);
            calculationParams.put("ybdx", JSON.toJSONString(forecastObjects));
            calculation = requireSuccess(
                    call("calculate", calculationParams), "执行洪水预报计算", source.name).getData();
        }

        List<Map<String, Object>> stationResults = new ArrayList<Map<String, Object>>();
        for (StationDefinition station : stations) {
            JSONObject stationParams = copy(sourceParams);
            stationParams.put("dx", station.forecastObject);
            stationParams.put("name", station.sectionName);
            Message result = requireSuccess(
                    call("result", stationParams), "查询电站预报成果", source.label + "/" + station.label);

            Map<String, Object> stationResult = new LinkedHashMap<String, Object>();
            stationResult.put("stationName", station.name);
            stationResult.put("stationLabel", station.label);
            stationResult.put("forecastObject", station.forecastObject);
            stationResult.put("sectionName", station.sectionName);
            stationResult.put("regionName", station.regionName);
            stationResult.put("forecastRainfall", stationForecastRainfall(regionRainfall, station));
            stationResult.put("intervalFlow", intervalFlow(result.getData()));
            stationResult.put("probabilityForecast", probabilityForecast(result.getData()));
            stationResult.put("result", result.getData());
            stationResults.add(stationResult);
        }

        Map<String, Object> sourceResult = new LinkedHashMap<String, Object>();
        sourceResult.put("sourceName", source.name);
        sourceResult.put("sourceLabel", source.label);
        sourceResult.put("calculation", calculation);
        sourceResult.put("stations", stationResults);
        LOGGER.info("重庆大唐单降雨源水文预报完成，source={}，stationCount={}，elapsedMs={}",
                source.name, stations.size(), elapsedMillis(started));
        return sourceResult;
    }

    private Message hydrologyResponse(JSONObject params, List<SourceDefinition> sources,
                                      List<StationDefinition> stations,
                                      List<String> forecastObjects, boolean calculate,
                                      List<Map<String, Object>> sourceResults) {
        Map<String, Object> context = context(params, sources);
        context.put("forecastObjects", forecastObjects);
        context.put("calculated", calculate);
        return new Message().ok(SUCCESS_CODE, "success")
                .addData("context", context)
                .addData("stations", stationMetadata(stations))
                .addData("sources", sourceResults);
    }

    private List<Map<String, Object>> stationRainfall(JSONObject sourceParams) {
        JSONArray stationUnits = sourceParams.getJSONArray("stationUnits");
        if (stationUnits == null || stationUnits.isEmpty()) {
            return Collections.emptyList();
        }
        List<Map<String, Object>> result = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < stationUnits.size(); i++) {
            JSONObject station = stationUnits.getJSONObject(i);
            JSONObject stationParams = copy(sourceParams);
            stationParams.put("type", "forecast");
            stationParams.put("ybdx", required(station, "ybdx"));
            stationParams.put("unitId", required(station, "unitId"));
            Message rainfall = requireSuccess(
                    call("stationRain", stationParams), "查询电站点雨量", station.getString("stationName"));
            Map<String, Object> item = new LinkedHashMap<String, Object>();
            item.put("stationName", station.getString("stationName"));
            item.put("forecastObject", station.getString("ybdx"));
            item.put("unitId", station.getString("unitId"));
            item.put("data", rainfall.getData());
            result.add(item);
        }
        return result;
    }

    /**
     * 从供应商“全部区间面雨量”结果中抽取当前电站对应区间。
     * 原始供应商结果不做修改；找不到配置区间时仍返回稳定空结构。
     */
    static Map<String, Object> stationForecastRainfall(Map<String, Object> regionRainfall,
                                                       StationDefinition station) {
        List<Map<String, Object>> headers = new ArrayList<Map<String, Object>>();
        Map<String, Object> timeHeader = new LinkedHashMap<String, Object>();
        timeHeader.put("prop", "Time");
        timeHeader.put("label", "时间");
        headers.add(timeHeader);

        Set<String> props = new LinkedHashSet<String>();
        if (regionRainfall != null) {
            collectRegionHeaders(regionRainfall.get("tableHeader"), station, headers, props);
        }

        List<Map<String, Object>> rows = new ArrayList<Map<String, Object>>();
        Object sourceRows = regionRainfall == null ? null : regionRainfall.get("tableData");
        if (sourceRows instanceof Collection) {
            for (Object sourceRow : (Collection<?>) sourceRows) {
                if (!(sourceRow instanceof Map)) continue;
                Map<?, ?> row = (Map<?, ?>) sourceRow;
                Map<String, Object> selected = new LinkedHashMap<String, Object>();
                selected.put("Time", row.containsKey("Time") ? row.get("Time") : row.get("time"));
                for (String prop : props) selected.put(prop, row.get(prop));
                rows.add(selected);
            }
        }

        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("regionName", station.regionName);
        result.put("available", !props.isEmpty());
        result.put("tableHeader", headers);
        result.put("tableData", rows);
        return result;
    }

    private static void collectRegionHeaders(Object node, StationDefinition station,
                                             List<Map<String, Object>> headers, Set<String> props) {
        if (node instanceof Collection) {
            for (Object item : (Collection<?>) node) collectRegionHeaders(item, station, headers, props);
            return;
        }
        if (!(node instanceof Map)) return;
        Map<?, ?> header = (Map<?, ?>) node;
        Object children = header.get("children");
        if (children instanceof Collection && !((Collection<?>) children).isEmpty()) {
            collectRegionHeaders(children, station, headers, props);
            return;
        }
        String prop = string(header.get("prop"));
        String showName = string(header.get("showName"));
        String forecastObject = string(header.get("ybdx"));
        if (isBlank(prop) || "Time".equalsIgnoreCase(prop)) return;
        if (!station.regionName.equals(showName)) return;
        if (!isBlank(forecastObject) && !station.forecastObject.equals(forecastObject)) return;

        Map<String, Object> selected = new LinkedHashMap<String, Object>();
        for (Map.Entry<?, ?> entry : header.entrySet()) {
            selected.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        headers.add(selected);
        props.add(prop);
    }

    /** 概率未配置时也固定保留字段，后续启用配置无需调整接口结构。 */
    static Map<String, Object> probabilityForecast(Map<String, Object> achievement) {
        Object intervals = achievement == null ? null : achievement.get("confidenceInterval");
        Object series = achievement == null ? null : achievement.get("probForecast");
        if (!(intervals instanceof Collection)) intervals = Collections.emptyList();
        if (!(series instanceof Map)) series = Collections.emptyMap();

        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("available", !((Collection<?>) intervals).isEmpty() && !((Map<?, ?>) series).isEmpty());
        result.put("confidenceInterval", intervals);
        result.put("probForecast", series);
        return result;
    }

    /**
     * 从原成果动态表头中单独抽取小区间预报流量。
     * 原 result 及其 tableHeader/tableData 不做任何修改，避免影响已联调的取数逻辑。
     */
    static Map<String, Object> intervalFlow(Map<String, Object> achievement) {
        Map<?, ?> resultData = achievement == null ? null : asMap(achievement.get("data"));
        List<Map<String, Object>> headers = new ArrayList<Map<String, Object>>();
        Map<String, Object> timeHeader = new LinkedHashMap<String, Object>();
        timeHeader.put("prop", "Time");
        timeHeader.put("label", "时间");
        headers.add(timeHeader);

        Set<String> props = new LinkedHashSet<String>();
        Object filteredHeaders = resultData == null ? null
                : filterIntervalFlowHeaders(resultData.get("tableHeader"), props);
        if (filteredHeaders instanceof Collection) {
            for (Object header : (Collection<?>) filteredHeaders) {
                if (header instanceof Map) {
                    headers.add(copyMap((Map<?, ?>) header));
                }
            }
        }

        List<Map<String, Object>> rows = new ArrayList<Map<String, Object>>();
        Object sourceRows = resultData == null ? null : resultData.get("tableData");
        if (!props.isEmpty() && sourceRows instanceof Collection) {
            for (Object sourceRow : (Collection<?>) sourceRows) {
                if (!(sourceRow instanceof Map)) continue;
                Map<?, ?> row = (Map<?, ?>) sourceRow;
                Map<String, Object> selected = new LinkedHashMap<String, Object>();
                selected.put("Time", row.containsKey("Time") ? row.get("Time") : row.get("time"));
                for (String prop : props) selected.put(prop, row.get(prop));
                rows.add(selected);
            }
        }

        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("available", !props.isEmpty());
        result.put("tableHeader", headers);
        result.put("tableData", rows);
        return result;
    }

    private static Object filterIntervalFlowHeaders(Object node, Set<String> props) {
        if (node instanceof Collection) {
            List<Object> selected = new ArrayList<Object>();
            for (Object item : (Collection<?>) node) {
                Object filtered = filterIntervalFlowHeaders(item, props);
                if (filtered != null) selected.add(filtered);
            }
            return selected;
        }
        if (!(node instanceof Map)) return null;

        Map<?, ?> header = (Map<?, ?>) node;
        Object children = header.get("children");
        if (children instanceof Collection && !((Collection<?>) children).isEmpty()) {
            Object filteredChildren = filterIntervalFlowHeaders(children, props);
            if (!(filteredChildren instanceof Collection) || ((Collection<?>) filteredChildren).isEmpty()) {
                return null;
            }
            Map<String, Object> selected = copyMap(header);
            selected.put("children", filteredChildren);
            return selected;
        }

        String prop = string(header.get("prop"));
        if (!isIntervalFlowProp(prop)) return null;
        props.add(prop);
        return copyMap(header);
    }

    private static boolean isIntervalFlowProp(String prop) {
        if (isBlank(prop)) return false;
        int separator = prop.lastIndexOf('-');
        String resultType = separator < 0 ? prop : prop.substring(separator + 1);
        return INTERVAL_FLOW_RESULT_TYPES.contains(resultType);
    }

    private static Map<?, ?> asMap(Object value) {
        return value instanceof Map ? (Map<?, ?>) value : null;
    }

    private static Map<String, Object> copyMap(Map<?, ?> source) {
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        for (Map.Entry<?, ?> entry : source.entrySet()) {
            result.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return result;
    }

    static List<Map<String, Object>> buildRainfallStatistics(Map<String, Object> rainData) {
        Object header = rainData.get("tableHeader");
        Object rows = rainData.get("tableData");
        Set<String> props = new LinkedHashSet<String>();
        collectLeafProps(header, props);
        props.remove("Time");
        props.remove("time");

        List<Map<String, Object>> result = new ArrayList<Map<String, Object>>();
        if (!(rows instanceof Collection)) {
            return result;
        }
        for (Object rowObject : (Collection<?>) rows) {
            if (!(rowObject instanceof Map)) {
                continue;
            }
            Map<?, ?> row = (Map<?, ?>) rowObject;
            Map<String, Object> statistic = new LinkedHashMap<String, Object>();
            Object time = row.containsKey("Time") ? row.get("Time") : row.get("time");
            statistic.put("time", time);
            Map<String, Integer> counts = emptyLevelCounts();
            int total = 0;
            for (String prop : props) {
                Double value = number(row.get(prop));
                if (value == null) {
                    continue;
                }
                RainfallLevel level = rainfallLevel(value);
                counts.put(level.code, counts.get(level.code) + 1);
                total++;
            }
            statistic.put("totalRegionCount", total);
            statistic.put("levelCounts", counts);
            result.add(statistic);
        }
        return result;
    }

    private static void collectLeafProps(Object node, Set<String> props) {
        if (node instanceof Collection) {
            for (Object item : (Collection<?>) node) {
                collectLeafProps(item, props);
            }
            return;
        }
        if (!(node instanceof Map)) {
            return;
        }
        Map<?, ?> map = (Map<?, ?>) node;
        Object children = map.get("children");
        if (children instanceof Collection && !((Collection<?>) children).isEmpty()) {
            collectLeafProps(children, props);
            return;
        }
        Object prop = map.get("prop");
        if (prop != null) {
            props.add(String.valueOf(prop));
        }
    }

    private static RainfallLevel rainfallLevel(double value) {
        for (RainfallLevel level : DEFAULT_RAINFALL_LEVELS) {
            if (level.matches(value)) {
                return level;
            }
        }
        return DEFAULT_RAINFALL_LEVELS.get(DEFAULT_RAINFALL_LEVELS.size() - 1);
    }

    private static Map<String, Integer> emptyLevelCounts() {
        Map<String, Integer> counts = new LinkedHashMap<String, Integer>();
        for (RainfallLevel level : DEFAULT_RAINFALL_LEVELS) {
            counts.put(level.code, 0);
        }
        return counts;
    }

    private static List<Map<String, Object>> rainfallLevelDefinitions() {
        List<Map<String, Object>> result = new ArrayList<Map<String, Object>>();
        for (RainfallLevel level : DEFAULT_RAINFALL_LEVELS) {
            Map<String, Object> item = new LinkedHashMap<String, Object>();
            item.put("code", level.code);
            item.put("label", level.label);
            item.put("minExclusive", level.minExclusive);
            item.put("maxInclusive", level.maxInclusive);
            result.add(item);
        }
        return result;
    }

    private List<SourceDefinition> sourceDefinitions(JSONObject params) {
        JSONArray array = params.getJSONArray("rainSources");
        if (array == null || array.isEmpty()) {
            Message available = requireSuccess(
                    call("sources", params), "查询预报降雨源", required(params, "userName"));
            Object sourceValue = available.getData().get("rainSource");
            if (!(sourceValue instanceof Collection) || ((Collection<?>) sourceValue).isEmpty()) {
                throw new IllegalArgumentException("当前会话没有可用的预报降雨源");
            }
            List<SourceDefinition> result = new ArrayList<SourceDefinition>();
            for (Object source : (Collection<?>) sourceValue) {
                result.add(new SourceDefinition(String.valueOf(source), String.valueOf(source)));
            }
            return result;
        }

        List<SourceDefinition> result = new ArrayList<SourceDefinition>();
        for (int i = 0; i < array.size(); i++) {
            Object value = array.get(i);
            if (value instanceof String) {
                result.add(new SourceDefinition(String.valueOf(value), String.valueOf(value)));
            } else {
                JSONObject source = array.getJSONObject(i);
                String name = required(source, "name");
                String label = source.getString("label");
                result.add(new SourceDefinition(name, isBlank(label) ? name : label));
            }
        }
        return result;
    }

    private List<StationDefinition> stationDefinitions(JSONObject params) {
        JSONArray array = params.getJSONArray("stations");
        if (array == null || array.isEmpty()) {
            throw new IllegalArgumentException("stations不能为空，需提供电站、预报对象和断面名称映射");
        }
        List<StationDefinition> result = new ArrayList<StationDefinition>();
        for (int i = 0; i < array.size(); i++) {
            JSONObject station = array.getJSONObject(i);
            String name = required(station, "name");
            String label = station.getString("label");
            String forecastObject = station.getString("forecastObject");
            String configuredObject = STATION_FORECAST_OBJECTS.get(name);
            forecastObject = resolveForecastObject(name, forecastObject);
            station.put("forecastObject", forecastObject);
            String sectionName = station.getString("sectionName");
            if (!isBlank(configuredObject) && isBlank(sectionName)) {
                sectionName = name;
                station.put("sectionName", sectionName);
            }
            String regionName = station.getString("regionName");
            result.add(new StationDefinition(name, isBlank(label) ? name : label,
                    required(station, "forecastObject"), required(station, "sectionName"),
                    isBlank(regionName) ? name + "区间" : regionName.trim()));
        }
        return result;
    }

    private List<String> forecastObjects(JSONObject params, List<StationDefinition> stations) {
        JSONArray configured = params.getJSONArray("forecastObjects");
        Set<String> result = new LinkedHashSet<String>();
        if (configured != null) {
            for (Object item : configured) {
                result.add(String.valueOf(item));
            }
        }
        for (StationDefinition station : stations) {
            result.add(station.forecastObject);
        }
        return new ArrayList<String>(result);
    }

    private static void prepareForecastObjects(JSONObject params, List<StationDefinition> stations) {
        JSONArray configured = params.getJSONArray("forecastObjects");
        if (configured != null && !configured.isEmpty()) {
            return;
        }
        Set<String> selected = new LinkedHashSet<String>();
        for (StationDefinition station : stations) {
            selected.add(station.forecastObject);
        }
        JSONArray forecastObjects = new JSONArray();
        forecastObjects.addAll(selected);
        params.put("forecastObjects", forecastObjects);
    }

    private List<Map<String, Object>> stationMetadata(List<StationDefinition> stations) {
        List<Map<String, Object>> result = new ArrayList<Map<String, Object>>();
        for (StationDefinition station : stations) {
            Map<String, Object> item = new LinkedHashMap<String, Object>();
            item.put("name", station.name);
            item.put("label", station.label);
            item.put("forecastObject", station.forecastObject);
            item.put("sectionName", station.sectionName);
            item.put("regionName", station.regionName);
            result.add(item);
        }
        return result;
    }

    private Map<String, Object> context(JSONObject params, List<SourceDefinition> sources) {
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        for (String key : Arrays.asList("userName", "ly", "fanAn", "falx", "timeStep", "isMax", "time", "ybms", "autoInitialize")) {
            if (params.containsKey(key)) {
                result.put(key, params.get(key));
            }
        }
        List<Map<String, String>> sourceMetadata = new ArrayList<Map<String, String>>();
        for (SourceDefinition source : sources) {
            Map<String, String> item = new LinkedHashMap<String, String>();
            item.put("name", source.name);
            item.put("label", source.label);
            sourceMetadata.add(item);
        }
        result.put("rainSources", sourceMetadata);
        return result;
    }

    private static void validateRainfallContext(JSONObject params) {
        required(params, "userName");
        required(params, "ly");
        required(params, "fanAn");
    }

    private static void validateHydrologyContext(JSONObject params) {
        validateRainfallContext(params);
        required(params, "falx");
    }

    private Message requireSuccess(Message message, String operation, String target) {
        if (message == null || !Boolean.TRUE.equals(message.getMeta().get("success"))) {
            String detail = message == null ? "无返回" : String.valueOf(message.getMeta().get("msg"));
            throw new IllegalStateException(operation + "失败（" + target + "）：" + detail);
        }
        return message;
    }

    private ReentrantLock lockFor(String userName) {
        ReentrantLock lock = userLocks.get(userName);
        if (lock != null) {
            return lock;
        }
        ReentrantLock created = new ReentrantLock();
        ReentrantLock previous = userLocks.putIfAbsent(userName, created);
        return previous == null ? created : previous;
    }

    private static Message busy(String operation) {
        return new Message().error(409, operation + "正在计算，请勿重复提交");
    }

    private static int sourceCount(JSONObject params) {
        JSONArray sources = params.getJSONArray("rainSources");
        return sources == null ? 0 : sources.size();
    }

    private static long elapsedMillis(long startedNanos) {
        return (System.nanoTime() - startedNanos) / 1_000_000L;
    }

    private static void copyResolvedInitializationContext(JSONObject source, JSONObject target) {
        for (String key : Arrays.asList("ly", "fanAn", "falx", "timeStep", "isMax", "time", "ybms",
                "type", "forecastObjects", "ybdx")) {
            if (source.containsKey(key)) {
                target.put(key, source.get(key));
            }
        }
    }

    private static boolean automatic(JSONObject params) {
        return !Boolean.FALSE.equals(params.getBoolean("autoInitialize"));
    }

    private JSONObject requestContext(JSONObject input, String page) {
        if (input == null) throw new IllegalArgumentException("queryParams不能为空");
        JSONObject params = copy(input);
        if (automatic(params)) {
            // 两个固定专用会话，每次完整重建且全过程串行；不占用登录用户的预报制作会话。
            params.put("userName", "cq-consultation-standalone-" + page);
            params.put("autoInitialize", true);
        } else {
            required(params, "userName");
        }
        return params;
    }

    private void initialize(JSONObject params) {
        if (automatic(params)) new ConsultationInitializer(this::call).initialize(params);
    }

    /** 仅封装现有调用，便于验证完整顺序，不改共享预报实现。 */
    protected Message call(String operation, JSONObject params) {
        long started = System.nanoTime();
        try {
            switch (operation) {
                case "first": return FloodResults.firstInit(params);
                case "defaults": return FloodResults.defaultData(params);
                case "conditions": return FloodResults.initReadConditions(params);
                case "init": return FloodResults.init(params);
                case "sources": return FloodResults.getAllFutureRainSource(params);
                case "rain": return FloodResults.getRainfallBySource(params);
                case "freshHydrologyRain":
                    // readData 已缓存默认源。独立实时会商必须用本批次的降雨重新驱动计算。
                    HydroForecastObj session = FloodResults.hfWebService.forecastMap.get(params.getString("userName"));
                    for (Object name : params.getJSONArray("forecastObjects")) {
                        HFForeObj object = session.getDoc().getForeObjRef(session.getRunConSet().getSchemeType(), name.toString());
                        object.getM_BaseDataSet().getRainDataMap().remove(params.getString("rainSourceName"));
                    }
                    return FloodResults.getRainfallBySource(params);
                case "region": return FloodResults.getAllRegionForeRainMap(params);
                case "basin": return FloodResults.basinSurfaceRainfall(params);
                case "stationRain": return FloodResults.getHistoryForecast(params);
                case "calculate": return FloodResults.floodCalculationForConsultation(params);
                case "result": return FloodResults.achievementDisplay(params);
                default: throw new IllegalArgumentException("未知调用：" + operation);
            }
        } catch (Exception e) {
            throw new IllegalStateException(operation + "调用失败：" + e.getMessage(), e);
        } finally {
            LOGGER.info("重庆大唐会商调用完成，operation={}，source={}，station={}，elapsedMs={}",
                    operation, params.getString("rainSourceName"), params.getString("name"),
                    elapsedMillis(started));
        }
    }

    private static JSONObject copy(JSONObject source) {
        return JSONObject.parseObject(source.toJSONString());
    }

    private static String required(JSONObject object, String key) {
        String value = object == null ? null : object.getString(key);
        if (isBlank(value)) {
            throw new IllegalArgumentException(key + "不能为空");
        }
        return value.trim();
    }

    private static boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }

    private static String string(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static Map<String, String> stationForecastObjects() {
        Map<String, String> result = new LinkedHashMap<String, String>();
        result.put("彭水", "乌江");
        result.put("银盘", "乌江");
        result.put("马岩洞", "乌江");
        result.put("藤子沟", "龙河");
        result.put("牛栏口", "龙河");
        result.put("鱼剑口", "龙河");
        result.put("角木塘", "芙蓉江");
        result.put("浩口", "芙蓉江");
        return Collections.unmodifiableMap(result);
    }

    /** 重庆大唐页面电站名兼容映射，供实时降雨与存库成果两个只读入口共同使用。 */
    static String resolveForecastObject(String stationName, String requested) {
        String configured = STATION_FORECAST_OBJECTS.get(stationName);
        if (!isBlank(configured) && (isBlank(requested) || stationName.equals(requested.trim()))) {
            return configured;
        }
        if (isBlank(requested)) throw new IllegalArgumentException("forecastObject不能为空");
        return requested.trim();
    }

    private static Double number(Object value) {
        if (value == null || String.valueOf(value).trim().isEmpty()) {
            return null;
        }
        try {
            return Double.valueOf(String.valueOf(value));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static String rootMessage(Throwable throwable) {
        // 优先保留编排层附带的步骤名，不能只取底层异常导致无法定位初始化失败阶段。
        if (!isBlank(throwable.getMessage())) return throwable.getMessage();
        Throwable current = throwable;
        while (current.getCause() != null) {
            current = current.getCause();
        }
        return isBlank(current.getMessage()) ? current.getClass().getSimpleName() : current.getMessage();
    }

    private static final class SourceDefinition {
        private final String name;
        private final String label;

        private SourceDefinition(String name, String label) {
            this.name = name;
            this.label = label;
        }
    }

    private static final class PreparedSource {
        private final SourceDefinition source;
        private final JSONObject params;

        private PreparedSource(SourceDefinition source, JSONObject params) {
            this.source = source;
            this.params = params;
        }
    }

    private static final class StationDefinition {
        private final String name;
        private final String label;
        private final String forecastObject;
        private final String sectionName;
        private final String regionName;

        private StationDefinition(String name, String label, String forecastObject, String sectionName,
                                  String regionName) {
            this.name = name;
            this.label = label;
            this.forecastObject = forecastObject;
            this.sectionName = sectionName;
            this.regionName = regionName;
        }
    }

    private static final class RainfallLevel {
        private final String code;
        private final String label;
        private final Double minExclusive;
        private final Double maxInclusive;
        private final boolean zeroOnly;

        private RainfallLevel(String code, String label, Double minExclusive, Double maxInclusive, boolean zeroOnly) {
            this.code = code;
            this.label = label;
            this.minExclusive = minExclusive;
            this.maxInclusive = maxInclusive;
            this.zeroOnly = zeroOnly;
        }

        private boolean matches(double value) {
            if (zeroOnly) {
                return value <= 0D;
            }
            boolean aboveMinimum = minExclusive == null || value > minExclusive;
            boolean belowMaximum = maxInclusive == null || value <= maxInclusive;
            return aboveMinimum && belowMaximum;
        }
    }
}
