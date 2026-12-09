package com.yr.wds.xinyidai.common.cev.flood.chongqingdatang.latestforecast;

import com.alibaba.fastjson.JSONObject;
import com.yr.wds.xinyidai.common.cev.flood.util.Message;
import org.springframework.web.bind.annotation.*;

/** 新增路由，不更改原 commonData 和上一版会商接口。 */
@CrossOrigin(originPatterns = "*")
@RestController
@RequestMapping("/forecast/consultation/latest-forecast")
public class LatestForecastController {
    private final LatestForecastService service;
    public LatestForecastController(LatestForecastService service) { this.service = service; }

    @RequestMapping(value = "/overview", method = {RequestMethod.GET, RequestMethod.POST})
    public Message overview(@RequestParam String condition) {
        JSONObject params;
        try { params = parse(condition); }
        catch (RuntimeException e) { return new Message().error(400, "condition必须是JSON对象，queryParams必须是对象"); }
        return service.overview(params);
    }

    @RequestMapping(value = "/plan-detail", method = {RequestMethod.GET, RequestMethod.POST})
    public Message detail(@RequestParam String condition) {
        JSONObject params;
        try { params = parse(condition); }
        catch (RuntimeException e) { return new Message().error(400, "condition必须是JSON对象，queryParams必须是对象"); }
        return service.detail(params);
    }

    private JSONObject parse(String condition) {
        JSONObject value = JSONObject.parseObject(condition);
        if (value == null) throw new IllegalArgumentException();
        if (!value.containsKey("queryParams")) return value;
        if (!(value.get("queryParams") instanceof JSONObject)) throw new IllegalArgumentException();
        return value.getJSONObject("queryParams");
    }
}
