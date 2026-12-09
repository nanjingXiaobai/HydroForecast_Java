package com.yr.wds.xinyidai.common.cev.flood.shortForecast;

import com.alibaba.fastjson.JSONObject;
import com.nari.slsd.hydro.backend.HFWebService;
import com.nari.slsd.hydro.backend.HydroForecastObj;
import com.nari.slsd.hydro.backend.unified.base.util.RSTime;
import com.nari.slsd.hydro.backend.unified.dobj.HFDataPoint;
import com.nari.slsd.hydro.backend.unified.dobj.HFForeResCharaData;
import com.nari.slsd.hydro.backend.unified.dobj.HFRunConSet;
import com.nari.slsd.hydro.backend.unified.dobj.HPSTimeDoubleValue;
import com.nari.slsd.hydro.backend.hf.model.SchemeModel.HFForeObj;
import com.nari.slsd.hydro.backend.hf.model.SchemeModel.HFScheme;
import com.nari.slsd.hydro.backend.hf.model.SchemeModel.HFModelScheme;
import com.nari.slsd.hydro.backend.hf.model.TopologyModel.HFPreStation;
import com.nari.slsd.hydro.backend.hf.model.TopologyModel.HFSchRegion;
import com.nari.slsd.hydro.backend.hf.model.TopologyModel.HFSchUnit;
import com.nari.slsd.hydro.backend.hf.model.TopologyModel.HFSection;
import com.nari.slsd.hydro.backend.hf.model.TopologyModel.HFSchOutSection;
import com.nari.slsd.hydro.backend.hf.model.TopologyModel.HFSchInterSection;
import com.yr.wds.xinyidai.common.cev.flood.util.Message;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.SimpleDateFormat;
import java.util.*;

/** 当前预报会话内按 preRegID = regionId 查询实测降雨，不改变会话条件。 */
public class StationRainfallQuery {
    private final HFWebService service;
    private final StationRegionRainfallReader regionReader;

    public StationRainfallQuery(HFWebService service) {
        this(service, new StationRegionRainfallReader());
    }

    StationRainfallQuery(HFWebService service, StationRegionRainfallReader regionReader) {
        this.service = service;
        this.regionReader = regionReader;
    }

    public Message query(JSONObject params) {
        try { params = ForecastQueryParameters.normalize(params, service); }
        catch (IllegalArgumentException e) { return new Message().error(400, e.getMessage()); }
        if (params == null) return new Message().error(400, "queryParams不能为空");
        for (String key : Arrays.asList("userName", "fanAn", "ybdx", "ly", "sectionName")) {
            if (params.getString(key) == null || params.getString(key).trim().isEmpty()) {
                String label = "ybdx".equals(key) ? "dx" : "sectionName".equals(key) ? "name" : "fanAn".equals(key) ? "modelSchName" : key;
                return new Message().error(400, label + "不能为空");
            }
        }
        int step;
        try {
            BigDecimal requested = params.getBigDecimal("timeStep");
            step = requested == null ? 1 : requested.intValueExact();
            if (step <= 0) throw new IllegalArgumentException();
        } catch (RuntimeException e) {
            return new Message().error(400, "timeStep必须是正整数");
        }
        String user = params.getString("userName");
        String model = params.getString("fanAn");
        String objectName = params.getString("ybdx");
        int sequenceType;
        try {
            sequenceType = params.get("type") == null ? 1 : params.getBigDecimal("type").intValueExact();
            if (sequenceType < 0 || sequenceType > 3) throw new IllegalArgumentException();
        } catch (RuntimeException e) {
            return new Message().error(400, "type必须是0、1、2或3");
        }
        if (service == null) return new Message().error(409, "洪水预报服务尚未初始化");
        HFScheme scheme = service.getSelectedScheme(user);
        if (scheme == null) return new Message().error(409, "请先初始化并加载当前用户的洪水预报数据");
        HFForeObj object = scheme.getForeObjByName(objectName);
        if (object == null) return new Message().error(400, "当前会话不存在该预报对象");
        List<String> models = service.getAllModelNameByForeObj(user, objectName);
        if (models == null || !models.contains(model)) return new Message().error(400, "当前预报对象不存在该模型方案");
        // 供应商签名为 userName、foreObjName、modelSchName、sectionName。
        if (service.getSectionObjByName(user, objectName, model,
                params.getString("sectionName")) == null) {
            return new Message().error(400, "当前流域及预报对象不存在该断面");
        }
        HFSection section;
        HFSchRegion region;
        try {
            section = resolveSection(object, model, params.getString("sectionName"));
            region = resolveRegion(section);
        } catch (IllegalArgumentException e) {
            return new Message().error(400, e.getMessage());
        }
        List<HFPreStation> configured = new ArrayList<>();
        for (HFSchRegion candidate : safe(object.getAllSubRegionVecRef(model))) {
            for (HFSchUnit unit : safe(candidate.getSubSchUnitVecRef())) {
                if (unit.getValid()) configured.addAll(safe(unit.getSubPreStaVecRef()));
            }
        }
        HFRunConSet run = service.getRunconset(user);
        if (run == null || run.getShowBTime() == null || run.getHisDBETime() == null
                || run.getTimeStep() <= 0 || run.getShowBTime().after(run.getHisDBETime())) {
            return new Message().error(409, "当前会话的历史时间范围尚未初始化");
        }
        String regionPointId;
        int displaySpan;
        try {
            regionPointId = StationRegionRainfallReader.pointId(section.getId());
            StationRegionRainfallReader.queryMark(run.getTimeType());
            displaySpan = Math.multiplyExact(step, run.getTimeStep());
        } catch (IllegalArgumentException | ArithmeticException e) {
            return new Message().error(400, e.getMessage());
        }
        // 查询到第一个展示时段所需的最早基础时段，保持供应商的时段结束时间标签。
        Calendar begin = RSTime.add((Calendar) run.getShowBTime().clone(), run.getTimeType(), 1 - run.getTimeStep());
        List<HPSTimeDoubleValue> databaseRows;
        try {
            databaseRows = regionReader.read(regionPointId, begin,
                    (Calendar) run.getHisDBETime().clone(), run.getTimeType());
        } catch (RuntimeException e) {
            return new Message().error(500, "区域面雨量数据库查询失败");
        }
        Map<Long, Double> regionRain = databaseRainfall(databaseRows, regionPointId, run, step);
        HydroForecastObj session = service.forecastMap.get(user);
        HFForeResCharaData result = session == null ? null : session.getSingleTypeCharaData(
                params.getString("ly"), objectName, model, params.getString("sectionName"), sequenceType);
        return build(region, configured,
                service.getHisPreRainDataMap(user, model, step),
                regionRain,
                result == null ? null : result.getRainDpVec(), run.getTimeType(), displaySpan)
                .addData("timeStep", step).addData("sectionName", params.getString("sectionName"))
                .addData("name", params.getString("sectionName")).addData("dx", objectName).addData("modelSchName", model)
                .addData("type", sequenceType).addData("stationRainfallSource", "sectionResult")
                .addData("regionRainfallSource", "database").addData("regionRainfallPointId", regionPointId);
    }

    static HFSection resolveSection(HFForeObj object, String model, String name) {
        HFModelScheme modelScheme = object.getRefByName(model);
        if (modelScheme == null) throw new IllegalArgumentException("当前预报对象不存在该模型方案");
        HFSection found = null;
        for (HFSection section : safe(object.getAllSections(Collections.singletonList(modelScheme)))) {
            if (section == null || !name.equals(section.getName())) continue;
            if (found != null) throw new IllegalArgumentException("当前模型方案存在同名断面，请检查配置");
            found = section;
        }
        if (found == null) throw new IllegalArgumentException("当前模型方案不存在该断面");
        return found;
    }

    /** 只取当前断面直接配置的区域，不能把上游断面的区域作为本站区域。 */
    static HFSchRegion resolveRegion(HFSection section) {
        List<HFSchRegion> regions = Collections.emptyList();
        String preferredId = null;
        if (section instanceof HFSchOutSection) {
            HFSchOutSection outlet = (HFSchOutSection) section;
            regions = safe(outlet.getSubSchRegVecRef());
            preferredId = outlet.getOutSecRegionId();
        } else if (section instanceof HFSchInterSection) {
            regions = safe(((HFSchInterSection) section).getSubSchRegVecRef());
        }
        Map<String, HFSchRegion> distinct = new LinkedHashMap<>();
        for (HFSchRegion region : regions) {
            if (region != null && region.getId() != null && !region.getId().trim().isEmpty()) {
                distinct.put(region.getId(), region);
            }
        }
        if (preferredId != null && distinct.containsKey(preferredId)) return distinct.get(preferredId);
        if (distinct.size() == 1) return distinct.values().iterator().next();
        if (distinct.isEmpty()) throw new IllegalArgumentException("当前断面未配置regionId，请检查方案配置");
        throw new IllegalArgumentException("当前断面对应多个区域，无法唯一确定regionId，请检查方案配置");
    }

    static Message build(HFSchRegion region, List<HFPreStation> configured,
                         Map<Calendar, Map<HFPreStation, String>> rainfall,
                         Map<Long, Double> areaRainfall, List<HFDataPoint> sectionRainfall,
                         RSTime.RSTimeType timeType, int step) {
        // 雨量站只用于展示，综合面雨量直接读取断面计算成果。
        SortedMap<String, HFPreStation> stations = new TreeMap<>();
        for (HFPreStation station : safe(configured)) {
            if (station == null || !station.isValid() || !region.getId().equals(station.getPreStaRegid())) continue;
            String id = station.getPreStaSenid();
            if (id == null || id.trim().isEmpty()) continue;
            stations.putIfAbsent(id, station);
        }
        List<JSONObject> headers = new ArrayList<>();
        headers.add(header("Time", "时间"));
        for (Map.Entry<String, HFPreStation> entry : stations.entrySet()) {
            JSONObject column = header(entry.getKey(), entry.getValue().getName());
            column.put("preRegId", entry.getValue().getPreStaRegid());
            headers.add(column);
        }
        headers.add(header("stationRainfall", "站点综合面雨量"));
        headers.add(header("regionRainfall", "区域面雨量"));
        headers.add(header("difference", "差值"));
        SortedMap<Long, Map<String, Double>> stationRows = new TreeMap<>();
        if (rainfall != null) for (Map.Entry<Calendar, Map<HFPreStation, String>> entry : rainfall.entrySet()) {
            Map<String, Double> row = new HashMap<>();
            if (entry.getValue() != null) for (Map.Entry<HFPreStation, String> point : entry.getValue().entrySet()) {
                HFPreStation station = point.getKey();
                if (station != null && region.getId().equals(station.getPreStaRegid())
                        && stations.containsKey(station.getPreStaSenid())) {
                    row.put(station.getPreStaSenid(), number(point.getValue()));
                }
            }
            if (!row.isEmpty()) stationRows.put(entry.getKey().getTimeInMillis(), row);
        }
        Map<Long, Double> regionRows = areaRainfall == null ? Collections.emptyMap() : areaRainfall;
        SortedSet<Long> times = new TreeSet<>(stationRows.keySet());
        times.addAll(regionRows.keySet());
        SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
        format.setTimeZone(TimeZone.getTimeZone("Asia/Shanghai"));
        List<JSONObject> rows = new ArrayList<>();
        Map<Long, HFDataPoint> sectionPoints = new HashMap<>();
        for (HFDataPoint point : safe(sectionRainfall)) {
            if (point != null && point.m_time != null) sectionPoints.put(point.m_time.getTimeInMillis(), point);
        }
        for (Long time : times) {
            JSONObject row = new JSONObject(true);
            row.put("Time", format.format(new Date(time)));
            Map<String, Double> values = stationRows.getOrDefault(time, Collections.emptyMap());
            for (Map.Entry<String, HFPreStation> entry : stations.entrySet()) {
                Double value = values.get(entry.getKey());
                row.put(entry.getKey(), value);
            }
            Double combined = rounded(sectionValue(sectionPoints, time, timeType, step));
            Double area = rounded(regionRows.get(time));
            row.put("stationRainfall", combined);
            row.put("regionRainfall", area);
            row.put("difference", combined == null || area == null ? null : rounded(area - combined));
            rows.add(row);
        }
        return new Message().ok(666, "success")
                .addData("regionId", region.getId()).addData("regionName", region.getName())
                .addData("unit", "mm")
                .addData("stationCount", stations.size())
                .addData("tableHeader", headers).addData("tableData", rows);
    }

    static Map<Long, Double> databaseRainfall(List<HPSTimeDoubleValue> rows, String pointId,
                                              HFRunConSet run, int step) {
        Map<Long, HFDataPoint> points = new HashMap<>();
        for (HPSTimeDoubleValue row : safe(rows)) {
            if (row == null || !pointId.equals(row.getId()) || row.getTime() == null) continue;
            Double value = number(row.getValue());
            long time = row.getTime().getTimeInMillis();
            HFDataPoint previous = points.get(time);
            if (previous != null && !Objects.equals(number(previous.getFirstValue()), value)) value = null;
            points.put(time, new HFDataPoint(pointId, (Calendar) row.getTime().clone(),
                    run.getTimeType(), 1, HFDataPoint.RAIN_HISTORY_FLAG, value == null ? Double.NaN : value));
        }
        int span = Math.multiplyExact(step, run.getTimeStep());
        Map<Long, Double> result = new TreeMap<>();
        Calendar time = RSTime.add((Calendar) run.getShowBTime().clone(), run.getTimeType(), span - run.getTimeStep());
        while (!time.after(run.getHisDBETime())) {
            result.put(time.getTimeInMillis(), sectionValue(points, time.getTimeInMillis(), run.getTimeType(), span));
            time = RSTime.add(time, run.getTimeType(), span);
        }
        return result;
    }

    /** 仅按显示时段累加已有断面雨量；原始时段缺失或粒度不匹配时不补零。 */
    static Double sectionValue(Map<Long, HFDataPoint> points, long time, RSTime.RSTimeType timeType, int step) {
        if (timeType == null) return null;
        Calendar end = Calendar.getInstance(TimeZone.getTimeZone("Asia/Shanghai"));
        end.setTimeInMillis(time);
        long begin = RSTime.add((Calendar) end.clone(), timeType, -step).getTimeInMillis();
        long cursor = time;
        double sum = 0;
        while (cursor > begin) {
            HFDataPoint point = points.get(cursor);
            if (point == null || point.m_timeType != timeType || point.m_timeStep <= 0) return null;
            Double value = number(point.getFirstValue());
            if (value == null) return null;
            long previous = RSTime.add((Calendar) point.m_time.clone(), timeType, -point.m_timeStep).getTimeInMillis();
            if (previous < begin || previous >= cursor) return null;
            sum += value;
            cursor = previous;
        }
        return sum;
    }

    private static <T> List<T> safe(List<T> values) {
        return values == null ? Collections.emptyList() : values;
    }

    private static JSONObject header(String prop, String label) {
        JSONObject header = new JSONObject(true);
        header.put("prop", prop);
        header.put("label", label);
        return header;
    }

    private static Double number(Object value) {
        if (value == null) return null;
        try {
            double number = Double.parseDouble(value.toString().trim());
            return Double.isFinite(number) && number >= 0 ? number : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Double rounded(Double value) {
        return value == null || !Double.isFinite(value) ? null
                : BigDecimal.valueOf(value).setScale(1, RoundingMode.HALF_UP).doubleValue();
    }
}
