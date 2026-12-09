package com.yr.wds.xinyidai.common.cev.flood.chongqingdatang.consultation;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.yr.wds.xinyidai.common.cev.flood.util.Message;
import java.util.function.BiFunction;

/** 独立会商页面的实时初始化；不读取结果管理、不保存方案。 */
final class ConsultationInitializer {
    private final BiFunction<String, JSONObject, Message> runner;

    ConsultationInitializer(BiFunction<String, JSONObject, Message> runner) {
        this.runner = runner;
    }

    void initialize(JSONObject params) {
        execute("first", params);
        JSONObject defaults = execute("defaults", params).getJSONObject("data");
        if (defaults == null) throw new IllegalStateException("默认预报条件为空");
        choose(params, "falx", defaults.getJSONArray("faList"));
        JSONObject basins = defaults.getJSONObject("lyMap");
        choose(params, "ly", basins == null ? null : basins.getJSONArray(params.getString("falx")));
        if (blank(params.getString("ybms"))) params.put("ybms", "实时预报模式");
        choose(params, "ybms", defaults.getJSONArray("ybList"));
        if (!"实时预报模式".equals(params.getString("ybms"))) {
            throw new IllegalArgumentException("独立会商页面仅支持实时预报模式");
        }
        if (blank(params.getString("time"))) {
            JSONObject times = defaults.getJSONObject("timeList");
            String time = times == null ? null : times.getString(params.getString("falx"));
            if (blank(time)) throw new IllegalStateException("当前方案类型未提供默认起报时间");
            params.put("time", time);
        }
        JSONObject objects = defaults.getJSONObject("ybObList");
        JSONArray available = objects == null ? null : objects.getJSONArray(params.getString("ly"));
        if (available == null || available.isEmpty()) throw new IllegalArgumentException("当前流域没有可用预报对象");
        JSONArray selected = params.getJSONArray("forecastObjects");
        if (selected == null || selected.isEmpty()) selected = JSONArray.parseArray(available.toJSONString());
        JSONArray stations = params.getJSONArray("stations");
        if (stations != null) {
            for (int i = 0; i < stations.size(); i++) {
                String object = stations.getJSONObject(i).getString("forecastObject");
                if (!selected.contains(object)) selected.add(object);
            }
        }
        for (Object object : selected) {
            if (!available.contains(object)) throw new IllegalArgumentException("当前流域不存在预报对象：" + object);
        }
        params.put("forecastObjects", selected);
        params.put("ybdx", JSON.toJSONString(selected));
        if (!params.containsKey("timeStep")) params.put("timeStep", 1);
        if (!params.containsKey("isMax")) params.put("isMax", false);
        if (!params.containsKey("type")) params.put("type", "1");
        execute("conditions", params);
        String requestedScheme = params.getString("fanAn");
        JSONObject initialized = execute("init", params);
        JSONArray schemes = initialized.getJSONArray("fanAn");
        if (schemes == null || schemes.isEmpty()) throw new IllegalStateException("初始化未返回可用模型方案fanAn");
        JSONArray names = new JSONArray();
        for (int i = 0; i < schemes.size(); i++) names.add(schemes.getJSONObject(i).getString("name"));
        // 原init会修改传入fanAn，必须恢复调用方明确指定的方案并验证。
        params.put("fanAn", requestedScheme);
        choose(params, "fanAn", names);
        JSONObject mapping = initialized.getJSONObject("initObj");
        if (stations != null) {
            for (int i = 0; i < stations.size(); i++) {
                JSONObject station = stations.getJSONObject(i);
                String section = station.getString("sectionName");
                if (mapping == null || !station.getString("forecastObject").equals(mapping.getString(section))) {
                    throw new IllegalArgumentException("初始化断面映射不匹配：" + section);
                }
            }
        }
    }

    private JSONObject execute(String operation, JSONObject params) {
        Message result = runner.apply(operation, params);
        if (result == null || !Boolean.TRUE.equals(result.getMeta().get("success"))) {
            throw new IllegalStateException("初始化步骤" + operation + "失败：" +
                    (result == null ? "无返回" : result.getMeta().get("msg")));
        }
        return new JSONObject(result.getData());
    }

    private static void choose(JSONObject params, String key, JSONArray choices) {
        if (choices == null || choices.isEmpty()) throw new IllegalArgumentException(key + "没有可用配置");
        String value = params.getString(key);
        if (blank(value)) params.put(key, choices.getString(0));
        else if (!choices.contains(value)) throw new IllegalArgumentException(key + "不在可用配置中：" + value);
    }

    private static boolean blank(String value) {
        return value == null || value.trim().isEmpty();
    }
}
