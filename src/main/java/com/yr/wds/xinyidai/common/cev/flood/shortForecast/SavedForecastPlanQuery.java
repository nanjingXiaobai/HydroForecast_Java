package com.yr.wds.xinyidai.common.cev.flood.shortForecast;

import com.alibaba.fastjson.JSONObject;
import com.nari.slsd.hps.dbmgr.conf.DBManager;
import com.nari.slsd.hydro.backend.unified.constant.EnumConstant.HFForeResType;
import com.nari.slsd.hydro.backend.unified.dobj.ADXLD;
import com.nari.slsd.hydro.backend.unified.dobj.HFData;
import com.nari.slsd.hydro.backend.unified.dobj.HFIdx;
import com.nari.slsd.rsdss.resources.StringConstant;
import com.yr.wds.xinyidai.common.cev.flood.util.Message;
import org.slf4j.LoggerFactory;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.*;

/** 所选存库批次的只读投影。无会话依赖，不计算、不切换方案、不自动取最新批次。 */
public class SavedForecastPlanQuery {
    private static final String MAKE = "预报制作时间", BASE = "预报依据时间", MAKER = "预报员";
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss")
            .withResolverStyle(ResolverStyle.STRICT);
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    public Message query(JSONObject params, int databaseType) {
        if (databaseType == 2) return new Message().error(400, "本接口用于HFIDX/ADXLD/HFDATA已保存成果，不支持STCD存储模式");
        JSONObject plan = new JSONObject(true);
        Set<String> modelNames = new LinkedHashSet<>();
        try {
            plan.put(MAKE, required(params, "forecastMakeTime"));
            plan.put(BASE, required(params, "forecastBaseTime"));
            plan.put(MAKER, required(params, "forecaster"));
            Object filter = params.get("modelName");
            if (filter != null && !(filter instanceof String))
                throw new IllegalArgumentException("modelName必须为字符串");
            if (filter != null && !filter.toString().trim().isEmpty()) {
                for (String name : filter.toString().split("、", -1)) {
                    if (name.trim().isEmpty()) throw new IllegalArgumentException("modelName包含空模型名称");
                    modelNames.add(name.trim());
                }
            }
            parse(plan.getString(MAKE));
            parse(plan.getString(BASE));
            if (!(params.get("modelSchemeDescription") instanceof String))
                throw new IllegalArgumentException("请传入modelSchemeDescription（旧方案可为空字符串）");
            plan.put("模型方案描述", params.getString("modelSchemeDescription"));
        } catch (IllegalArgumentException ex) {
            return new Message().error(400, ex.getMessage());
        }
        try {
            List<Map<String, String>> indexes = indexes(plan, databaseType);
            if (indexes == null) throw new IllegalStateException("成果索引读取失败");
            if (indexes.isEmpty()) return new Message().error(404, "指定已保存方案不存在或没有成果序列");
            Map<List<String>, Station> stations = new LinkedHashMap<>();
            Set<String> ids = new HashSet<>();
            Set<String> warnings = new LinkedHashSet<>();
            for (Map<String, String> raw : indexes) {
                if (raw == null) throw new IllegalStateException("存在空成果索引");
                Map<String, String> index = new LinkedHashMap<>(raw);
                for (String key : Arrays.asList(MAKE, BASE, MAKER)) {
                    String value = index.get(key);
                    if (value != null && !value.trim().isEmpty() && !value.equals(plan.getString(key)))
                        throw new IllegalStateException("成果索引与所选批次不一致");
                    index.put(key, plan.getString(key));
                }
                String model = index.get("模型方案名称");
                if (!modelNames.isEmpty() && (model == null || !modelNames.contains(model.trim()))) continue;
                String id = required(new JSONObject(new LinkedHashMap<String, Object>(index)), "预报点号");
                if (!ids.add(id)) throw new IllegalStateException("同一批次存在重复预报点号：" + id);
                String code = resultCode(index.get("预报结果类型"));
                // 仅投影倾向值成果；在读取明细前过滤其他降雨情景。
                if (code != null && !code.contains("FPAvg")) continue;
                String metric = metric(code);
                if (!Arrays.asList("flow", "waterLevel", "outflow").contains(metric)) {
                    warnings.add("未纳入非水位/流量成果：" + index.get("预报结果类型"));
                    continue;
                }
                String name = index.get("预报断面");
                if (name == null || name.trim().isEmpty()) {
                    name = "未命名断面(" + id + ")";
                    warnings.add("部分旧成果缺少断面名称，已按点号独立展示");
                }
                String scenario = "倾向值";
                String corrected = String.valueOf(code.contains("RC"));
                String object = index.get(StringConstant.foreobjString);
                List<String> key = Arrays.asList(object, name, index.get("模型方案名称"), scenario, corrected,
                        index.get("时间类型"), index.get("时间间隔"));
                Station station = stations.get(key);
                if (station == null) {
                    station = new Station(key);
                    stations.put(key, station);
                }
                if (!station.metrics.add(metric)) throw new IllegalStateException(name + "同一模型情景存在重复" + metric);
                if (!"小时".equals(index.get("时间类型")) || !"1".equals(index.get("时间间隔")))
                    warnings.add(name + "不是已确认的1小时成果，按存库时刻返回");
                Points points = readPoints(index);
                if (points.rows.isEmpty()) warnings.add(name + "的" + index.get("预报结果类型") + "没有保存明细");
                Set<String> seen = new HashSet<>();
                for (JSONObject point : points.rows) {
                    String time = point.getString("Time");
                    if (time == null || !seen.add(time)) throw new IllegalStateException(id + "存在空或重复成果时间");
                    JSONObject row = station.rows.computeIfAbsent(time,
                            t -> json("time", t, "rainfall", null, "waterLevel", null, "flow", null, "outflow", null));
                    row.put(metric, point.get("value"));
                    Double rain = point.getDouble("rainfall");
                    if (rain != null) {
                        Double previous = row.getDouble("rainfall");
                        if (previous != null && Double.compare(previous, rain) != 0)
                            warnings.add(name + "部分时刻各成果保存雨量不一致，优先使用预报流量对应雨量");
                        if (previous == null || "flow".equals(metric)) row.put("rainfall", rain);
                    }
                }
            }
            if (stations.isEmpty()) warnings.add(modelNames.isEmpty() ? "所选方案没有可返回的倾向值水位/流量成果"
                    : "所选模型没有可返回的倾向值水位/流量成果");
            Map<String, Integer> groupsPerName = new HashMap<>();
            for (Station station : stations.values()) groupsPerName.merge(station.key.get(1), 1, Integer::sum);
            List<JSONObject> stationResults = new ArrayList<>();
            for (Station station : stations.values()) {
                JSONObject result = json("stationName", station.key.get(1), "data", new ArrayList<>(station.rows.values()));
                // 普通单模型方案只返回名称和数据；确有多组时才附带区分字段。
                if (groupsPerName.get(station.key.get(1)) > 1) {
                    result.put("forecastObject", station.key.get(0));
                    result.put("modelName", station.key.get(2));
                    result.put("scenario", station.key.get(3));
                    result.put("corrected", Boolean.valueOf(station.key.get(4)));
                    result.put("timeType", station.key.get(5));
                    result.put("timeStep", station.key.get(6));
                }
                stationResults.add(result);
            }
            JSONObject result = json("stations", stationResults);
            if (!warnings.isEmpty()) result.put("warnings", new ArrayList<>(warnings));
            return new Message().ok(666, "success").addData("data", result);
        } catch (Exception ex) {
            LoggerFactory.getLogger(SavedForecastPlanQuery.class).error("已保存方案完整成果查询失败", ex);
            return new Message().error(500, "已保存方案完整成果查询失败，请检查日志；未返回可能混批的部分成果");
        }
    }

    protected List<Map<String, String>> indexes(JSONObject plan, int databaseType) {
        List<HFIdx> selected = queryRows("SELECT " + HFIdx.strFields
                        + " FROM HFIDX WHERE YBT=? AND YBDT=? AND YBR=?",
                HFIdx.class, new Object[]{parse(plan.getString(MAKE)), parse(plan.getString(BASE)), plan.getString(MAKER)});
        if (selected == null) throw new IllegalStateException("方案索引读取失败");
        Map<String, String> descriptions = new HashMap<>();
        Set<String> selectedIds = new HashSet<>();
        for (HFIdx row : selected) {
            String description = row.getSchname() == null ? "" : row.getSchname();
            String previous = descriptions.put(row.getAdid(), description);
            if (previous != null && !previous.equals(description))
                throw new IllegalStateException("相同成果键属于多个方案描述，无法安全读取");
            if (description.equals(plan.getString("模型方案描述"))) selectedIds.add(row.getAdid());
        }
        if (selectedIds.isEmpty()) return Collections.emptyList();
        List<Map<String, String>> result = new ArrayList<>();
        Set<String> found = new HashSet<>();
        for (Map<String, String> row : batchIndexes(plan, databaseType)) {
            if (selectedIds.contains(row.get("预报点号"))) {
                Map<String, String> copy = new LinkedHashMap<>(row);
                copy.put("模型方案描述", plan.getString("模型方案描述"));
                result.add(copy);
                found.add(row.get("预报点号"));
            }
        }
        if (!found.equals(selectedIds)) throw new IllegalStateException("方案成果索引未完整返回");
        return result;
    }

    protected List<Map<String, String>> batchIndexes(JSONObject plan, int databaseType) {
        return FloodResultInformationNew.readIndexes(new LinkedHashMap<String, Object>(plan), databaseType);
    }

    static String format(Calendar time) { return TIME.format(LocalDateTime.ofInstant(time.toInstant(), ZONE)); }

    static JSONObject publicPlan(JSONObject plan) {
        return json("forecastMakeTime", plan.getString(MAKE), "forecastBaseTime", plan.getString(BASE),
                "forecaster", plan.getString(MAKER), "modelSchemeDescription", plan.getString("模型方案描述"));
    }

    protected Points readPoints(Map<String, String> index) {
        String id = index.get("预报点号");
        Calendar make = parse(index.get(MAKE)), base = parse(index.get(BASE));
        // 沿用原结果管理的键语义：页面制作时间 -> YBT/T，页面依据时间 -> YBDT。
        List<ADXLD> saved = queryRows("SELECT ADID,T,DT,D,S,FP,YBDT FROM ADXLD WHERE ADID=? AND T=? AND YBDT=? ORDER BY DT",
                ADXLD.class, new Object[]{id, make, base});
        if (saved == null) throw new IllegalStateException("ADXLD读取失败");
        Points points = new Points("ADXLD");
        for (ADXLD row : saved) {
            if (row == null || !id.equals(row.getAdid())
                    || !same(make, row.getT()) || !same(base, row.getYbdt()))
                throw new IllegalStateException("明细与成果键不一致");
            points.rows.add(point(row.getDt(), row.getFp(), row.getD()));
        }
        if (!saved.isEmpty()) return points;
        // CS HFDATA没有YBDT，多个依据时间共用ADID/T时不可安全回退。
        List<HFIdx> siblings = queryRows("SELECT " + HFIdx.strFields + " FROM HFIDX WHERE ADID=? AND YBT=?",
                HFIdx.class, new Object[]{id, make});
        if (siblings == null || siblings.size() != 1 || !same(base, siblings.get(0).getYbdt())
                || !Objects.equals(index.get(MAKER), siblings.get(0).getYbr()))
            throw new IllegalStateException("HFDATA无法唯一关联所选批次");
        List<HFData> legacy = queryRows("SELECT " + HFData.strFields + " FROM HFDATA WHERE ADID=? AND T=? ORDER BY DT",
                HFData.class, new Object[]{id, make});
        if (legacy == null) throw new IllegalStateException("HFDATA读取失败");
        points = new Points("HFDATA");
        for (HFData row : legacy) {
            if (row == null || !id.equals(row.getAdid()) || !same(make, row.getT()))
                throw new IllegalStateException("CS明细与成果键不一致");
            points.rows.add(point(row.getDt(), row.getFp(), row.getD()));
        }
        return points;
    }

    protected <T> List<T> queryRows(String sql, Class<T> type, Object[] values) {
        return DBManager.executeSql(sql, type, values, "WDS");
    }

    protected String resultCode(String description) {
        if (description == null || description.trim().isEmpty()) return null;
        for (HFForeResType type : HFForeResType.values()) {
            if (type.name().equals(description) || Objects.equals(description, HFForeResType.getForeResTypeDescription(type)))
                return type.name();
        }
        return null;
    }

    static String metric(String code) {
        if (code == null) return "unknown";
        if (code.endsWith("ZCal")) return "waterLevel";
        if (code.contains("Out") && code.endsWith("QCal")) return "outflow";
        if (code.contains("Reg") && code.endsWith("QCal")) return "intervalFlow";
        if (code.endsWith("QCal") || "forecastQSer".equals(code) || "MixHisQSer".equals(code)) return "flow";
        if (code.startsWith("m_Reg") || code.startsWith("m_WholeReg")) return "rainfall";
        return "unknown";
    }

    static JSONObject point(Calendar time, Double rainfall, Double value) {
        if (time == null) throw new IllegalStateException("成果时间为空");
        return json("Time", TIME.format(LocalDateTime.ofInstant(time.toInstant(), ZONE)),
                "rainfall", finite(rainfall), "value", finite(value));
    }

    private static Double finite(Double value) { return value == null || !Double.isFinite(value) ? null : value; }
    private static boolean same(Calendar a, Calendar b) { return b != null && a.getTimeInMillis() == b.getTimeInMillis(); }
    static Calendar parse(String time) {
        try { return GregorianCalendar.from(LocalDateTime.parse(time, TIME).atZone(ZONE)); }
        catch (RuntimeException ex) { throw new IllegalArgumentException("时间必须是有效的yyyy-MM-dd HH:mm:ss格式"); }
    }
    private static String required(JSONObject params, String key) {
        if (params != null && params.get(key) != null && !(params.get(key) instanceof String))
            throw new IllegalArgumentException(key + "必须为字符串");
        String value = params == null ? null : params.getString(key);
        if (value == null || value.trim().isEmpty()) throw new IllegalArgumentException("请传入所选已保存方案的" + key);
        return value.trim();
    }
    static JSONObject json(Object... entries) {
        JSONObject result = new JSONObject(true);
        for (int i = 0; i < entries.length; i += 2) result.put((String) entries[i], entries[i + 1]);
        return result;
    }
    static class Points {
        final String source;
        final List<JSONObject> rows = new ArrayList<>();
        Points(String source) { this.source = source; }
    }
    private static class Station {
        final List<String> key;
        final Set<String> metrics = new HashSet<>();
        final SortedMap<String, JSONObject> rows = new TreeMap<>();
        Station(List<String> key) { this.key = key; }
    }
}
