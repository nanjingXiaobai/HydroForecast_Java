package com.yr.wds.xinyidai.common.cev.flood.shortForecast;

import com.alibaba.fastjson.JSONObject;
import com.nari.slsd.hps.dbmgr.conf.DBManager;
import com.nari.slsd.hydro.backend.HFWebService;
import com.nari.slsd.hydro.backend.HydroForecastObj;
import com.nari.slsd.hydro.backend.unified.base.util.RSTime;
import com.nari.slsd.hydro.backend.unified.dobj.HFIdx;
import com.nari.slsd.hydro.backend.unified.dobj.HFSchemeType;
import com.nari.slsd.rsdss.resources.StringConstant;
import com.yr.wds.xinyidai.common.cev.flood.util.Message;
import java.io.File;
import java.text.SimpleDateFormat;
import java.util.*;

/** 默认计算的同步返回适配器：用独立保存描述关联本次批次，禁止按最新时间猜测。 */
final class DefaultForecastResponse {
    private DefaultForecastResponse() { }

    static Message run(HFWebService service, File window, File schemeFile,
                       String user, String scheme, Calendar time, int defaultType) {
        String batch = "API-" + UUID.randomUUID().toString();
        Message response = new Message().addData("batchId", batch)
                .addData("schemeName", scheme).addData("forecastTime", format(time))
                .addData("results", new ArrayList<>());
        try {
            HFSchemeType type = HFSchemeType.getSchemeTypeByName(scheme);
            if (type == null) return response.error(400, "schemeName无效");
            Calendar begin = RSTime.StandardizeTime((Calendar) time.clone(), type.getTimeType());
            if (HFWebService.window.getDBTYPE() != -1) {
                begin = RSTime.add((Calendar) time.clone(), type.getTimeType(), type.getForeStep());
            }
            HydroForecastObj forecast = new HydroForecastObj(window, schemeFile);
            List<String> basins = service.getAllBasinNameList(scheme);
            if (basins == null || basins.isEmpty()) return response.error(400, "方案没有可计算的流域");
            for (String basin : basins) {
                List<String> objects = service.getAllForeObjNameList(scheme, basin);
                if (!forecast.initReadConditions(scheme, StringConstant.RealTimeForecastMode,
                        (Calendar) begin.clone(), basin, objects)) {
                    throw new IllegalStateException("预报初始化失败");
                }
                Map<String, Vector<String>> models = new LinkedHashMap<>();
                for (String object : objects) models.put(object, new Vector<>(forecast.getAllModelNameByForeObj(object)));
                forecast.readData();
                forecast.forecast(false);
                forecast.saveForecastResult(user, batch, models);
            }
        } catch (Exception e) {
            org.slf4j.LoggerFactory.getLogger(DefaultForecastResponse.class).error("默认预报失败 batch={}", batch, e);
            return response.error(500, "计算或保存异常，可能已有部分成果，请核对后再重试")
                    .addData("resultStatus", "NOT_READY");
        }
        response.ok(200, "计算完成");
        try {
            List<HFIdx> plans = DBManager.executeSql("SELECT " + HFIdx.strFields
                    + " FROM HFIDX WHERE SCHNAME=? AND YBR=? ORDER BY ADID,YBT,YBDT",
                    HFIdx.class, new Object[]{batch, user}, "WDS");
            if (plans == null || plans.isEmpty()) throw new IllegalStateException("本批次没有已保存成果");
            List<JSONObject> results = new ArrayList<>();
            for (HFIdx plan : plans) {
                JSONObject key = new JSONObject();
                key.put(StringConstant.forecastId, plan.getAdid());
                key.put(StringConstant.ForecastMakeTimeString, format(plan.getYbt()));
                key.put(StringConstant.ForecastBaseTimeString, format(plan.getYbdt()));
                key.put("方案描述", batch);
                Map<String, List<JSONObject>> detail = FloodResultInformationNew.readDefaultSavedResult(key);
                List<JSONObject> series = simplify(plan, detail);
                if (series.isEmpty()) throw new IllegalStateException("本批次存在缺少过程值的成果");
                results.addAll(series);
            }
            return response.addData("results", results).addData("resultStatus", "READY")
                    .addData("resultMessage", "成果读取完成");
        } catch (Exception e) {
            org.slf4j.LoggerFactory.getLogger(DefaultForecastResponse.class).error("成果读取失败 batch={}", batch, e);
            return response.addData("resultStatus", "READ_FAILED")
                    .addData("resultMessage", "计算已完成，成果读取或存库确认失败，请通过结果管理核对，勿重复提交计算");
        }
    }

    static List<JSONObject> simplify(HFIdx plan, Map<String, List<JSONObject>> detail) {
        List<JSONObject> output = new ArrayList<>();
        if (detail == null || detail.get("tableData") == null || detail.get("tableData").isEmpty()) return output;
        for (JSONObject header : detail.get("tableHeader")) {
            String prop = header.getString("prop");
            if ("Time".equals(prop)) continue;
            String label = header.getString("label");
            if (label == null) label = prop;
            int open = Math.max(label.lastIndexOf('('), label.lastIndexOf('（'));
            boolean hasUnit = open >= 0 && (label.endsWith(")") || label.endsWith("）"));
            JSONObject series = new JSONObject(true);
            series.put("stationName", plan.getSecName() == null ? plan.getForeObjName() : plan.getSecName());
            series.put("modelName", plan.getModelName());
            series.put("resultType", hasUnit ? label.substring(0, open) : label);
            series.put("unit", hasUnit ? label.substring(open + 1, label.length() - 1) : "");
            series.put("seriesId", plan.getAdid() + ":" + format(plan.getYbt()) + ":" + prop);
            List<JSONObject> points = new ArrayList<>();
            for (JSONObject row : detail.get("tableData")) {
                JSONObject point = new JSONObject(true);
                point.put("time", row.getString("Time"));
                String raw = row.getString(prop);
                Double value = null;
                if (raw != null && !raw.trim().isEmpty()) {
                    try { double number = Double.parseDouble(raw); if (Double.isFinite(number)) value = number; }
                    catch (NumberFormatException ignored) { }
                }
                point.put("value", value);
                points.add(point);
            }
            points.sort(Comparator.comparing(p -> p.getString("time")));
            series.put("points", points);
            output.add(series);
        }
        return output;
    }

    private static String format(Calendar time) {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(time.getTime());
    }
}
