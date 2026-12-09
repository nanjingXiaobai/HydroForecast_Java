package com.yr.wds.xinyidai.common.cev.flood.shortForecast;

import com.alibaba.fastjson.JSONObject;
import com.nari.slsd.hydro.backend.HFWebService;
import com.nari.slsd.hydro.backend.unified.dobj.HFRunConSet;
import java.util.LinkedHashSet;
import java.util.Set;

/** 与成果展示接口统一入参，同时兼容早期新增接口的命名。 */
final class ForecastQueryParameters {
    private ForecastQueryParameters() { }

    static JSONObject normalize(JSONObject source, HFWebService service) {
        if (source == null) throw new IllegalArgumentException("queryParams不能为空");
        JSONObject result = new JSONObject();
        result.putAll(source);
        alias(result, "dx", "ybdx");
        alias(result, "name", "sectionName");
        alias(result, "name", "currentStationName");
        alias(result, "referenceDx", "referenceYbdx");
        alias(result, "modelSchName", "fanAn");
        String model = result.getString("fanAn");
        if (model == null || model.trim().isEmpty()) {
            String user = result.getString("userName");
            HFRunConSet run = service == null || user == null ? null : service.getRunconset(user);
            Set<String> selected = new LinkedHashSet<>();
            if (run != null && run.getModelSchNameArr() != null) {
                for (String name : run.getModelSchNameArr()) {
                    if (name != null && !name.trim().isEmpty()) selected.add(name.trim());
                }
            }
            if (selected.isEmpty()) throw new IllegalArgumentException("当前会话未选择模型方案，请传modelSchName或先选择方案");
            if (selected.size() > 1) throw new IllegalArgumentException("当前会话选择了多个模型方案，请明确传modelSchName");
            model = selected.iterator().next();
        }
        result.put("fanAn", model.trim());
        result.put("modelSchName", model.trim());
        return result;
    }

    private static void alias(JSONObject params, String canonical, String legacy) {
        if (params.containsKey(canonical)) params.put(legacy, params.get(canonical));
    }
}
