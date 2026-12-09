package com.yr.wds.xinyidai.common.cev.flood.shortForecast;

import com.alibaba.fastjson.JSONObject;
import com.nari.slsd.hydro.backend.HFWebService;
import com.nari.slsd.hydro.backend.HydroForecastObj;
import com.nari.slsd.hydro.backend.hf.model.SchemeModel.*;
import com.nari.slsd.hydro.backend.hf.model.TopologyModel.HFSection;
import com.nari.slsd.hydro.backend.unified.dobj.*;
import com.yr.wds.xinyidai.common.cev.flood.util.Message;
import java.math.BigDecimal;
import java.text.SimpleDateFormat;
import java.util.*;

/** 读取本次计算的校正流量并按系数派生小水电曲线，不修改供应商成果。 */
public class SmallHydroForecastQuery {
    private final HFWebService service;

    public SmallHydroForecastQuery(HFWebService service) { this.service = service; }

    public Message references(JSONObject params) {
        try {
            params = normalize(params);
            Context context = context(params);
            List<JSONObject> stations = new ArrayList<>();
            for (Reference reference : findReferences(context, null, null)) {
                JSONObject item = new JSONObject(true);
                item.put("label", reference.name);
                item.put("value", reference.name);
                item.put("stationName", reference.name);
                item.put("name", reference.name);
                item.put("dx", reference.objectName);
                item.put("modelSchName", context.model);
                item.put("ybdx", reference.objectName);
                item.put("fanAn", context.model);
                item.put("type", context.type);
                stations.add(item);
            }
            return metadata(context).addData("referenceStations", stations)
                    .addData("defaultAdjustmentFactor", BigDecimal.ONE);
        } catch (QueryException e) {
            return new Message().error(e.code, e.getMessage());
        }
    }

    public Message calculate(JSONObject params) {
        try {
            params = normalize(params);
            Context context = context(params);
            String current = required(params, "currentStationName");
            String referenceName = required(params, "referenceStationName");
            BigDecimal factor;
            try {
                factor = params.getBigDecimal("adjustmentFactor");
                if (factor == null || factor.signum() < 0 || !Double.isFinite(factor.doubleValue())) {
                    throw new IllegalArgumentException();
                }
            } catch (RuntimeException e) {
                throw new QueryException(400, "adjustmentFactor必须是大于等于0的有限数值");
            }
            String objectName = params.getString("referenceYbdx");
            if (objectName != null && objectName.trim().isEmpty()) objectName = null;
            List<Reference> matches = findReferences(context, referenceName, objectName);
            if (matches.isEmpty()) throw new QueryException(409, "当前方案未找到该参考电站的有效预报校正流量，请先完成预报计算或刷新参考电站列表");
            if (matches.size() > 1) throw new QueryException(400, "存在同名参考电站，请同时传referenceDx（所属预报对象中文名）");
            Reference reference = matches.get(0);
            Message result = curve(reference.points, current, reference.name, factor);
            result.addData("referenceYbdx", reference.objectName);
            result.addData("name", current).addData("referenceDx", reference.objectName);
            addMetadata(result, context);
            return result;
        } catch (QueryException e) {
            return new Message().error(e.code, e.getMessage());
        }
    }

    private Context context(JSONObject params) {
        if (params == null) throw new QueryException(400, "queryParams不能为空");
        Context c = new Context();
        c.user = required(params, "userName");
        c.basin = required(params, "ly");
        c.model = required(params, "fanAn");
        try {
            c.type = params.get("type") == null ? 1 : params.getBigDecimal("type").intValueExact();
            if (c.type < 0 || c.type > 3) throw new IllegalArgumentException();
        } catch (RuntimeException e) { throw new QueryException(400, "type必须是0、1、2或3"); }
        if (service == null || service.forecastMap == null) throw new QueryException(409, "请先初始化洪水预报会话");
        c.scheme = service.getSelectedScheme(c.user);
        c.session = service.forecastMap.get(c.user);
        HFRunConSet run = service.getRunconset(c.user);
        if (c.scheme == null || c.session == null || run == null || run.getForeBTime() == null
                || run.getForeETime() == null || run.getForeBTime().after(run.getForeETime())) {
            throw new QueryException(409, "请先初始化并完成当前用户的预报计算");
        }
        if (c.scheme.getBasinByName(c.basin) == null) throw new QueryException(400, "当前方案不存在该流域");
        String[] selected = run.getModelSchNameArr();
        if (selected != null && selected.length > 0 && !Arrays.asList(selected).contains(c.model)) {
            throw new QueryException(400, "modelSchName不属于当前计算选择的模型方案");
        }
        c.begin = run.getForeBTime().getTimeInMillis();
        c.end = run.getForeETime().getTimeInMillis();
        return c;
    }

    private JSONObject normalize(JSONObject params) {
        try { return ForecastQueryParameters.normalize(params, service); }
        catch (IllegalArgumentException e) { throw new QueryException(400, e.getMessage()); }
    }

    private List<Reference> findReferences(Context c, String stationName, String requestedObject) {
        List<Reference> references = new ArrayList<>();
        String schemeName = HFSchemeType.getSchemeTypeName(c.scheme.getSchemeType());
        Set<String> objects = new LinkedHashSet<>(safe(service.getAllForeObjNameList(schemeName, c.basin)));
        for (String objectName : objects) {
            if (requestedObject != null && !requestedObject.equals(objectName)) continue;
            HFForeObj object = c.scheme.getForeObjByName(objectName);
            if (object == null || !object.isCalc()) continue;
            HFModelScheme model = object.getRefByName(c.model);
            if (model == null) continue;
            Set<String> seen = new HashSet<>();
            for (HFSection section : safe(object.getAllSections(Collections.singletonList(model)))) {
                if (section == null || section.getName() == null || section.getName().trim().isEmpty()) continue;
                String name = section.getName();
                if (stationName != null && !stationName.equals(name)) continue;
                if (!seen.add(name)) throw new QueryException(400, "预报对象" + objectName + "存在同名断面" + name + "，请检查配置");
                HFForeResCharaData data = c.session.getSingleTypeCharaData(c.basin, objectName, c.model, name, c.type);
                SortedMap<Long, BigDecimal> points = forecastPoints(data == null ? null : data.getFlowRCDpVec(), c.begin, c.end);
                if (points.values().stream().noneMatch(Objects::nonNull)) continue;
                references.add(new Reference(name, objectName, points));
            }
        }
        references.sort(Comparator.comparing((Reference r) -> r.name).thenComparing(r -> r.objectName));
        return references;
    }

    static SortedMap<Long, BigDecimal> forecastPoints(List<HFDataPoint> data, long begin, long end) {
        SortedMap<Long, BigDecimal> points = new TreeMap<>();
        for (HFDataPoint point : safe(data)) {
            if (point == null || point.m_time == null) continue;
            long time = point.m_time.getTimeInMillis();
            if (time < begin || time > end) continue;
            Double value = point.getFirstValue();
            BigDecimal number = value == null || !Double.isFinite(value) || value < 0 ? null : BigDecimal.valueOf(value);
            if (points.containsKey(time) && !Objects.equals(points.get(time), number)) number = null;
            points.put(time, number);
        }
        return points;
    }

    static Message curve(SortedMap<Long, BigDecimal> points, String current, String reference, BigDecimal factor) {
        List<JSONObject> rows = new ArrayList<>();
        List<String> times = new ArrayList<>();
        List<BigDecimal> referenceValues = new ArrayList<>(), currentValues = new ArrayList<>();
        for (Map.Entry<Long, BigDecimal> point : points.entrySet()) {
            BigDecimal value = point.getValue();
            BigDecimal calculated = value == null ? null : value.multiply(factor);
            if (calculated != null && !Double.isFinite(calculated.doubleValue())) {
                throw new QueryException(400, "调整系数过大，计算结果超出有效范围");
            }
            String time = format(point.getKey());
            JSONObject row = new JSONObject(true);
            row.put("Time", time); row.put("referenceFlow", value); row.put("forecastFlow", calculated);
            rows.add(row); times.add(time); referenceValues.add(value); currentValues.add(calculated);
        }
        JSONObject refSeries = new JSONObject(true), currentSeries = new JSONObject(true);
        refSeries.put("name", reference); refSeries.put("type", "line"); refSeries.put("data", referenceValues);
        currentSeries.put("name", current); currentSeries.put("type", "line"); currentSeries.put("data", currentValues);
        return new Message().ok(666, "success")
                .addData("currentStationName", current).addData("referenceStationName", reference)
                .addData("adjustmentFactor", factor).addData("unit", "m³/s")
                .addData("tableData", rows).addData("xAxis", times).addData("series", Arrays.asList(refSeries, currentSeries));
    }

    private Message metadata(Context c) { Message m = new Message().ok(666, "success"); addMetadata(m,c); return m; }
    private void addMetadata(Message m, Context c) {
        m.addData("modelSchName", c.model).addData("fanAn", c.model).addData("type", c.type).addData("flowSource", "forecastCorrectedFlow")
                .addData("forecastBeginTime", format(c.begin)).addData("forecastEndTime", format(c.end));
    }
    private static String required(JSONObject p, String key) {
        String value = p.getString(key);
        if (value == null || value.trim().isEmpty()) throw new QueryException(400, key + "不能为空");
        return value.trim();
    }
    private static String format(long time) {
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
        f.setTimeZone(TimeZone.getTimeZone("Asia/Shanghai")); return f.format(new Date(time));
    }
    private static <T> List<T> safe(List<T> value) { return value == null ? Collections.emptyList() : value; }
    private static class Context {
        String user, basin, model; int type; long begin, end; HFScheme scheme; HydroForecastObj session;
    }
    private static class Reference {
        final String name, objectName; final SortedMap<Long, BigDecimal> points;
        Reference(String name, String objectName, SortedMap<Long, BigDecimal> points) {
            this.name = name; this.objectName = objectName; this.points = points;
        }
    }
    private static class QueryException extends IllegalArgumentException {
        final int code;
        QueryException(int code, String message) { super(message); this.code = code; }
    }
}
