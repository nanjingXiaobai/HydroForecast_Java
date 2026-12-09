package com.yr.wds.xinyidai.common.cev.flood.shortForecast;

import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.nari.slsd.hydro.backend.HFWebService;
import com.nari.slsd.hydro.backend.HydroForecastObj;
import com.nari.slsd.hydro.backend.hf.model.SchemeModel.HFForeObj;
import com.nari.slsd.hydro.backend.hf.model.SchemeModel.HFDataSet;
import com.nari.slsd.hydro.backend.hf.model.TopologyModel.HFSchFirstSection;
import com.nari.slsd.hydro.backend.unified.base.util.RSTime;
import com.nari.slsd.hydro.backend.unified.dobj.HFDataPoint;
import com.nari.slsd.hydro.backend.unified.dobj.HFRunConSet;
import com.nari.slsd.hydro.backend.unified.dobj.HFSchemeType;
import com.yr.wds.xinyidai.common.cev.flood.util.Message;
import java.text.SimpleDateFormat;
import java.util.*;

/** 边界流量交互：沿用水库交互的表格及 data/ybdx/dm/Time 结构，不修改历史流量或数据库。 */
public class BoundaryFlowInteraction {
    private final HFWebService service;
    public BoundaryFlowInteraction(HFWebService service) { this.service = service; }

    /** 仅在响应副本隐藏读取调度结果；读取出力计划正常返回，不修改配置或限制保存。 */
    public static Map<String, Map<String, Object>> visibleMethods(Map<String, Map<String, Object>> source) {
        if (source == null) return null;
        Map<String, Map<String, Object>> result = new LinkedHashMap<>();
        source.forEach((name, settings) -> {
            JSONObject copy = JSONObject.parseObject(JSONObject.toJSONString(settings));
            JSONArray methods = copy.getJSONArray("方法列表");
            if (methods != null) methods.removeIf(item -> {
                String label = ((JSONObject) item).getString("方法名");
                return "读取调度结果".equals(label);
            });
            result.put(name, copy);
        });
        return result;
    }

    /**
     * 设置单个边界的方法并局部生成未来流量，不重建用户会话、不调用整流域初始化。
     * methodNo 使用供应商方法号；paramValue 为该方法参数值。
     * 存在人工值时默认拒绝覆盖，前端确认后可传 overwriteManual=true。
     * 在数据集副本完成生成和校验后再提交，生成失败不覆盖原方法或流量。
     */
    public Message refreshMethod(JSONObject params) {
        try {
            HydroForecastObj session = session(params);
            synchronized (session) {
                HFRunConSet run = conditions(session, params);
                String objectName = text(params, "ybdx"), name = text(params, "dm");
                Boundary boundary = resolve(boundaries(session, objectName, params.getString("ly")), name);
                require(params.get("methodNo") instanceof Integer, "methodNo必须是整数方法号");
                int methodNo = params.getIntValue("methodNo");
                List<HFSchFirstSection> matching = new ArrayList<>();
                for (HFSchFirstSection section : boundary.object.getallFirstSections(boundary.object.getModelSchList()))
                    if (name.equals(section.getName())) matching.add(section);
                HFSchFirstSection originalSection = matching.get(0);
                // copyNew() 无条件复制计算算法；仅取边界流量不需要算法，未配置算法的断面也必须可用。
                HFSchFirstSection selected = new HFSchFirstSection() {
                    @Override public com.nari.slsd.hydro.backend.hf.model.TopologyModel.HFDataSource getSelectedDataSource() {
                        return originalSection.getSelectedDataSource();
                    }
                };
                selected.setName(originalSection.getName());
                selected.setParent(originalSection.getParent());
                selected.setPlanloadConfig(originalSection.getPlanloadConfig());
                selected.setOutflowPlanId(originalSection.getOutflowPlanId());
                selected.setParamVal(originalSection.getParamVal());
                // 上下限由上层会话方法补充，断面的原始方法列表没有这些字段。
                Map<String, Map<String, Object>> settings = service.getBoundarySettingMethods(
                        text(params, "userName"), HFSchemeType.getSchemeTypeName(run.getSchemeType()));
                if (settings == null || settings.get(name) == null)
                    throw new IllegalStateException("当前边界方法配置不可用，请重新读取条件设置");
                JSONArray methods = JSONObject.parseObject(JSONObject.toJSONString(settings.get(name))).getJSONArray("方法列表");
                if (methods == null) throw new IllegalStateException("当前边界缺少方法列表");
                JSONObject method = null;
                for (int i = 0; i < methods.size(); i++)
                    if (methods.getJSONObject(i).getIntValue("方法号") == methodNo) method = methods.getJSONObject(i);
                require(method != null, "当前边界不支持该方法号");
                JSONObject parameter = method.getJSONObject("方法参数");
                int paramValue = selected.getParamVal();
                if (parameter != null) {
                    if (parameter.getInteger("参数下限") == null || parameter.getInteger("参数上限") == null)
                        throw new IllegalStateException("当前方法缺少参数范围，请检查方案时段配置");
                    require(params.get("paramValue") instanceof Integer, "该方法需要整数paramValue");
                    paramValue = params.getIntValue("paramValue");
                    require(paramValue >= parameter.getIntValue("参数下限") && paramValue <= parameter.getIntValue("参数上限"), "paramValue超出方法允许范围");
                }
                selected.setSelType(methodNo);
                selected.setParamVal(paramValue);
                HFDataSet original = boundary.object.getM_BaseDataSet();
                HFDataSet staged = original.copyNew();
                Collection<Calendar> grid = times(run).values();
                for (Calendar time : grid) {
                    HFDataPoint point = original.getDataPoint(boundary.sensor, time, run.getTimeType(), run.getTimeStep());
                    if (point == null) continue;
                    if (point.getValue(HFDataPoint.FLOW_FORECAST_HANDLE_FLAG) != null && !params.getBooleanValue("overwriteManual"))
                        throw new IllegalStateException("当前边界存在人工修改流量，请确认覆盖后传overwriteManual=true");
                    HFDataPoint clean = point.copyNew();
                    clean.clearValue(HFDataPoint.FLOW_FORECAST_FLAG);
                    clean.clearValue(HFDataPoint.FLOW_FORECAST_HANDLE_FLAG);
                    staged.addDataPoint(clean);
                }
                if (!generate(staged, selected, run))
                    throw new IllegalStateException("边界流量生成失败，原设置及数据未修改");
                List<HFDataPoint> pending = new ArrayList<>();
                for (Calendar time : grid) {
                    HFDataPoint generated = staged.getDataPoint(boundary.sensor, time, run.getTimeType(), run.getTimeStep());
                    Double value = generated == null ? null : generated.getValue(HFDataPoint.FLOW_FORECAST_FLAG);
                    if (value == null || !Double.isFinite(value) || value < 0)
                        throw new IllegalStateException("边界流量缺测或无效：" + format(time) + "，原设置及数据未修改");
                    HFDataPoint old = original.getDataPoint(boundary.sensor, time, run.getTimeType(), run.getTimeStep());
                    HFDataPoint merged = old == null ? generated.copyNew() : old.copyNew();
                    merged.clearValue(HFDataPoint.FLOW_FORECAST_HANDLE_FLAG);
                    merged.putValue(HFDataPoint.FLOW_FORECAST_FLAG, value);
                    pending.add(merged);
                }
                for (HFDataPoint point : pending) original.addDataPoint(point);
                for (HFSchFirstSection section : matching) {
                    section.setSelType(methodNo);
                    section.setParamVal(paramValue);
                }
                boundary.object.setCalc(false);
                return new Message().ok(666, "success").addData("rowCount", pending.size());
            }
        } catch (IllegalArgumentException e) { return new Message().error(400, e.getMessage()); }
          catch (IllegalStateException e) { return new Message().error(409, e.getMessage()); }
    }

    /** 独立取数步骤便于测试；供应商异常保留完整日志，对客户端返回结构化错误。 */
    boolean generate(HFDataSet data, HFSchFirstSection section, HFRunConSet run) {
        try {
            return data.readFirstSecForeDB(section, run);
        } catch (RuntimeException e) {
            org.slf4j.LoggerFactory.getLogger(BoundaryFlowInteraction.class)
                    .error("边界方法取数失败，断面={}，方法号={}", section.getName(), section.getSelType(), e);
            throw new IllegalStateException("边界方法取数失败，原设置及数据未修改，请检查后台日志", e);
        }
    }

    /** 查询 dx=[{预报对象:[边界断面名]}]；空断面数组表示查询该对象全部边界。 */
    public Message query(JSONObject params) {
        try {
            HydroForecastObj session = session(params);
            synchronized (session) {
                HFRunConSet run = conditions(session, params);
                JSONArray dx = params.getJSONArray("dx");
                require(dx != null && !dx.isEmpty(), "dx不能为空，格式为[{预报对象:[边界断面名]}]");
                List<Boundary> selected = new ArrayList<>();
                Set<String> identities = new HashSet<>();
                for (int i = 0; i < dx.size(); i++) {
                    JSONObject item = dx.getJSONObject(i);
                    require(item != null && !item.isEmpty(), "dx中不能有空对象");
                    for (String objectName : item.keySet()) {
                        List<Boundary> boundaries = boundaries(session, objectName, params.getString("ly"));
                        JSONArray names = item.getJSONArray(objectName);
                        require(names != null, "dx中断面名称必须是数组");
                        for (Object name : names) resolve(boundaries, String.valueOf(name));
                        for (Boundary boundary : boundaries) {
                            if (names.isEmpty() || names.contains(boundary.name)) {
                                require(identities.add(boundary.prop), "重复或冲突的边界列，请勿重复选择断面");
                                selected.add(boundary);
                            }
                        }
                    }
                }
                List<JSONObject> headers = new ArrayList<>();
                headers.add(json("prop", "Time", "label", "时间"));
                for (Boundary b : selected) {
                    JSONObject column = json("label", "流量(m³/s)", "showName", "流量", "prop", b.prop,
                            "edit", true, "unit", "m³/s", "type", "line", "sericesType", "line",
                            "ybdx", b.object.getName(), "dm", b.name);
                    headers.add(json("label", b.object.getName() + "-" + b.name,
                            "children", Collections.singletonList(column)));
                }
                List<JSONObject> rows = new ArrayList<>();
                for (Calendar time : times(run).values()) {
                    JSONObject row = json("Time", format(time));
                    for (Boundary b : selected) {
                        HFDataPoint point = b.object.getM_BaseDataSet().getDataPoint(b.sensor, time, run.getTimeType(), run.getTimeStep());
                        // 缺测保留 null，不能把“无数据”伪装成真实的零流量。
                        row.put(b.prop, point == null ? null : point.getValueByOrder(HFDataPoint.FLOW_FORECAST_FLAG));
                    }
                    rows.add(row);
                }
                return new Message().ok(666, "success").addData("data", json("tableHeader", headers,
                        "tableData", rows, "nameSelect", Collections.emptyList()));
            }
        } catch (IllegalArgumentException e) { return new Message().error(400, e.getMessage()); }
          catch (IllegalStateException e) { return new Message().error(409, e.getMessage()); }
    }

    /** 修改 data=[{ybdx,dm,data:[{Time,流量}]}]。整批先校验，再写入会话；不自动计算、入库。 */
    public Message update(JSONObject params) {
        try {
            HydroForecastObj session = session(params);
            synchronized (session) {
                HFRunConSet run = conditions(session, params);
                Map<String, Calendar> grid = times(run);
                JSONArray data = params.getJSONArray("data");
                require(data != null && !data.isEmpty(), "data不能为空");
                List<Change> changes = new ArrayList<>();
                Set<String> targets = new HashSet<>();
                for (int i = 0; i < data.size(); i++) {
                    JSONObject group = data.getJSONObject(i);
                    require(group != null, "data分组不能为空");
                    Boundary b = resolve(boundaries(session, text(group, "ybdx"), params.getString("ly")), text(group, "dm"));
                    JSONArray rows = group.getJSONArray("data");
                    require(rows != null && !rows.isEmpty(), "断面的data不能为空");
                    for (int j = 0; j < rows.size(); j++) {
                        JSONObject row = rows.getJSONObject(j);
                        require(row != null && row.size() == 2 && row.containsKey("Time") && row.containsKey("流量"),
                                "每行仅支持Time、流量两个字段");
                        Calendar time = grid.get(text(row, "Time"));
                        require(time != null, "Time必须使用查询返回的时刻，且位于当前预报范围内");
                        double value;
                        try { value = Double.parseDouble(String.valueOf(row.get("流量"))); }
                        catch (RuntimeException e) { throw new IllegalArgumentException("流量必须是非负有限数字"); }
                        require(Double.isFinite(value) && value >= 0, "流量必须是非负有限数字");
                        // 同一预报对象内同一数据源共享输入，拒绝同批重复写，避免后值覆盖前值。
                        require(targets.add(b.object.getName() + "\u0000" + b.sensor + "\u0000" + format(time)),
                                "同一边界数据源的同一时刻不能重复提交");
                        changes.add(new Change(b, time, value));
                    }
                }
                for (Change c : changes) {
                    // 与边界 forecast() 的 selectedid、时间类型、步长保持一致；人工预报值优先于原值。
                    HFDataPoint original = c.boundary.object.getM_BaseDataSet().getDataPoint(
                            c.boundary.sensor, c.time, run.getTimeType(), run.getTimeStep());
                    HFDataPoint edited = original == null ? new HFDataPoint(c.boundary.sensor, c.time,
                            run.getTimeType(), run.getTimeStep(), HFDataPoint.FLOW_FORECAST_HANDLE_FLAG, c.value)
                            : original.copyNew();
                    // 供应商 addDataPoint 会替换数据点，先复制原数据，保留原始值及其他类型值。
                    edited.putValue(HFDataPoint.FLOW_FORECAST_HANDLE_FLAG, c.value);
                    c.boundary.object.addHandleDataToDataSet(c.boundary.sensor, edited);
                }
                return new Message().ok(666, "success");
            }
        } catch (IllegalArgumentException e) { return new Message().error(400, e.getMessage()); }
          catch (IllegalStateException e) { return new Message().error(409, e.getMessage()); }
    }

    private HydroForecastObj session(JSONObject params) {
        require(params != null, "queryParams不能为空");
        String user = text(params, "userName");
        HydroForecastObj session = service == null || service.forecastMap == null ? null : service.forecastMap.get(user);
        if (session == null) throw new IllegalStateException("用户预报会话不存在或已过期，请先初始化");
        return session;
    }

    private HFRunConSet conditions(HydroForecastObj session, JSONObject params) {
        HFRunConSet run = session.getRunConSet();
        if (run == null || run.getForeBTime() == null || run.getForeETime() == null || session.getSelectedScheme() == null)
            throw new IllegalStateException("请先完成flood_init读取数据");
        require(run.getRunMode() == HFRunConSet.HFRunMode.RealTimeForecast, "边界预报流量交互仅支持实时预报模式");
        require(run.getTimeStep() > 0, "当前方案计算步长无效");
        if (params.containsKey("falx")) require(HFSchemeType.getSchemeTypeName(run.getSchemeType()).equals(params.getString("falx")),
                "falx与当前初始化方案不一致，请重新初始化");
        return run;
    }

    private List<Boundary> boundaries(HydroForecastObj session, String objectName, String basin) {
        // 必须取得计算文档里的引用，而不是配置副本，保证写入的是 forecast() 使用的数据集。
        if (session.getDoc() == null) throw new IllegalStateException("请先完成flood_init读取数据");
        HFForeObj object = session.getDoc().getForeObjRef(session.getRunConSet().getSchemeType(), objectName);
        require(object != null, "当前方案不存在预报对象：" + objectName);
        if (basin != null && !basin.isEmpty()) {
            // foreObj.bsnName 可能仍是模板文字“流域”；按供应商父级拓扑查询实际所属关系。
            String schemeName = HFSchemeType.getSchemeTypeName(session.getRunConSet().getSchemeType());
            List<String> basinNames = service.getAllBasinNameList(schemeName);
            require(basinNames != null && basinNames.contains(basin), "当前方案不存在流域：" + basin);
            List<String> objectNames = service.getAllForeObjNameList(schemeName, basin);
            require(objectNames != null && objectNames.contains(objectName), "ly与预报对象所属流域不一致");
        }
        if (object.getM_BaseDataSet() == null || object.getM_BaseDataSet().getBeginTime() == null)
            throw new IllegalStateException("预报对象尚未读数，请先完成flood_init：" + objectName);
        HFRunConSet run = session.getRunConSet();
        if (object.getM_BaseDataSet().getEndTime() == null
                || object.getM_BaseDataSet().getBeginTime().after(run.getForeBTime())
                || object.getM_BaseDataSet().getEndTime().before(run.getForeETime())
                || object.getM_BaseDataSet().getTimeType() != run.getTimeType()
                || object.getM_BaseDataSet().getTimeStep() != run.getTimeStep())
            throw new IllegalStateException("数据集与当前预报时间、步长不一致，请重新完成flood_init");
        Map<String, Boundary> unique = new LinkedHashMap<>();
        for (HFSchFirstSection section : object.getallFirstSections(object.getModelSchList())) {
            require(section.getSelectedDataSource() != null, "边界断面未配置数据源：" + section.getName());
            String sensor = section.getSelectedDataSource().getSelectedid();
            require(sensor != null && !sensor.trim().isEmpty(), "边界断面未配置有效数据源：" + section.getName());
            Boundary b = new Boundary(object, section.getName(), sensor);
            Boundary previous = unique.putIfAbsent(b.name, b);
            require(previous == null || previous.sensor.equals(sensor), "同名边界断面配置了不同数据源，无法按dm定位：" + b.name);
        }
        return new ArrayList<>(unique.values());
    }

    private Boundary resolve(List<Boundary> list, String name) {
        for (Boundary b : list) if (b.name.equals(name)) return b;
        throw new IllegalArgumentException("当前预报对象不存在边界断面：" + name);
    }

    /** 包含起报和预报结束时刻，与供应商边界计算的时间循环一致。 */
    private Map<String, Calendar> times(HFRunConSet run) {
        Map<String, Calendar> grid = new LinkedHashMap<>();
        Calendar start = run.getForeBTime(), end = run.getForeETime();
        require(!end.before(start), "预报结束时间早于开始时间");
        for (int i = 0; ; i++) {
            require(i < 100000, "预报时段数过大");
            Calendar time = RSTime.add(start, run.getTimeType(), Math.multiplyExact(run.getTimeStep(), i));
            if (time.after(end)) break;
            grid.put(format(time), time);
        }
        return grid;
    }
    private static String format(Calendar time) {
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
        f.setTimeZone(time.getTimeZone()); return f.format(time.getTime());
    }
    private static String text(JSONObject o, String key) {
        String value = o.getString(key); require(value != null && !value.trim().isEmpty(), key + "不能为空"); return value;
    }
    private static void require(boolean valid, String error) { if (!valid) throw new IllegalArgumentException(error); }
    private static JSONObject json(Object... pairs) {
        JSONObject result = new JSONObject(true);
        for (int i = 0; i < pairs.length; i += 2) result.put((String)pairs[i], pairs[i + 1]);
        return result;
    }
    private static class Boundary {
        final HFForeObj object; final String name, sensor, prop;
        Boundary(HFForeObj object, String name, String sensor) {
            this.object = object; this.name = name; this.sensor = sensor;
            this.prop = object.getName() + "-" + name + "流量";
        }
    }
    private static class Change {
        final Boundary boundary; final Calendar time; final double value;
        Change(Boundary boundary, Calendar time, double value) { this.boundary = boundary; this.time = time; this.value = value; }
    }
}
