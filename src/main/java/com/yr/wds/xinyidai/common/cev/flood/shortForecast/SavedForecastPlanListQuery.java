package com.yr.wds.xinyidai.common.cev.flood.shortForecast;

import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.nari.slsd.hps.dbmgr.conf.DBManager;
import com.nari.slsd.hydro.backend.unified.dobj.HFIdx;
import com.yr.wds.xinyidai.common.cev.flood.util.Message;
import org.slf4j.LoggerFactory;
import java.util.*;
import static com.yr.wds.xinyidai.common.cev.flood.shortForecast.SavedForecastPlanQuery.*;

/** 结果管理中的存库方案列表；SCHNAME为模型方案描述，MODELNAME为模型方案名称。 */
public class SavedForecastPlanListQuery {
    public Message query(JSONObject params, int databaseType) {
        if (databaseType == 2) return new Message().error(400, "本接口不支持STCD存储模式");
        StringBuilder sql = new StringBuilder("SELECT " + HFIdx.strFields + " FROM HFIDX WHERE ");
        List<Object> arguments = new ArrayList<>();
        try {
            if (params == null) throw new IllegalArgumentException("请传入bTime和eTime");
            Calendar begin = parse(params.getString("bTime")), end = parse(params.getString("eTime"));
            if (begin.after(end)) throw new IllegalArgumentException("bTime不能晚于eTime");
            Object filter = params.get("isYBTOrYBDT");
            if (filter != null && !(filter instanceof Boolean)) throw new IllegalArgumentException("isYBTOrYBDT必须是布尔值");
            String column = Boolean.FALSE.equals(filter) ? "YBDT" : "YBT";
            sql.append(column).append(">=? AND ").append(column).append("<=?");
            arguments.add(begin); arguments.add(end);
            if (params.get("ybrList") != null) {
                if (!(params.get("ybrList") instanceof JSONArray)) throw new IllegalArgumentException("ybrList必须是预报员数组");
                JSONArray makers = params.getJSONArray("ybrList");
                if (makers.isEmpty()) return new Message().ok(666, "success").addData("data", Collections.emptyList());
                sql.append(" AND YBR IN (");
                for (int i = 0; i < makers.size(); i++) {
                    if (!(makers.get(i) instanceof String) || makers.getString(i).trim().isEmpty())
                        throw new IllegalArgumentException("预报员不能为空");
                    if (i > 0) sql.append(',');
                    sql.append('?'); arguments.add(makers.getString(i));
                }
                sql.append(')');
            }
            sql.append(" ORDER BY ").append(column).append(" DESC,YBT DESC,YBDT DESC,YBR,SCHNAME,ADID");
        } catch (IllegalArgumentException ex) {
            return new Message().error(400, ex.getMessage());
        }
        try {
            return new Message().ok(666, "success").addData("data", group(read(sql.toString(), arguments.toArray())));
        } catch (Exception ex) {
            LoggerFactory.getLogger(SavedForecastPlanListQuery.class).error("已保存方案列表查询失败", ex);
            return new Message().error(500, "已保存方案列表查询失败，请检查日志");
        }
    }

    protected List<HFIdx> read(String sql, Object[] arguments) {
        return DBManager.executeSql(sql, HFIdx.class, arguments, "WDS");
    }

    static List<JSONObject> group(List<HFIdx> rows) {
        if (rows == null) throw new IllegalStateException("方案列表读取失败");
        Map<List<String>, JSONObject> plans = new LinkedHashMap<>();
        Map<List<String>, Set<String>> namesByPlan = new LinkedHashMap<>();
        for (HFIdx row : rows) {
            if (row == null || row.getYbt() == null || row.getYbdt() == null || row.getYbr() == null
                    || row.getYbr().trim().isEmpty()) throw new IllegalStateException("方案缺少定位字段");
            String description = row.getSchname() == null ? "" : row.getSchname();
            List<String> key = Arrays.asList(format(row.getYbt()), format(row.getYbdt()), row.getYbr(), description);
            JSONObject plan = plans.computeIfAbsent(key, k -> json("forecastMakeTime", k.get(0),
                    "forecastBaseTime", k.get(1), "forecaster", k.get(2), "modelSchemeDescription", k.get(3), "sequenceCount", 0));
            Set<String> names = namesByPlan.computeIfAbsent(key, k -> new LinkedHashSet<>());
            String model = row.getModelName();
            if (model != null && !model.trim().isEmpty()) names.add(model.trim());
            plan.put("sequenceCount", plan.getIntValue("sequenceCount") + 1);
        }
        plans.forEach((key, plan) -> plan.put("modelName", String.join("、", namesByPlan.get(key))));
        return new ArrayList<>(plans.values());
    }
}
