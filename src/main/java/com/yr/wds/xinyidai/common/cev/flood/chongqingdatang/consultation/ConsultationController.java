package com.yr.wds.xinyidai.common.cev.flood.chongqingdatang.consultation;

import com.alibaba.fastjson.JSONObject;
import com.yr.wds.xinyidai.common.cev.flood.util.Message;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 重庆大唐调度会商新增接口。
 *
 * <p>请求继续沿用现有前端的 condition 表单参数，避免引入另一套请求协议。</p>
 */
@CrossOrigin(originPatterns = "*")
@RestController
@RequestMapping("/forecast/consultation")
public class ConsultationController {

    private final ConsultationService consultationService;

    @Autowired
    public ConsultationController(ConsultationService consultationService) {
        this.consultationService = consultationService;
    }

    /** 流域降雨预报：一次返回多预报源下的各层级降雨和统计结果。 */
    @RequestMapping(value = "/basin-rainfall", method = {RequestMethod.POST, RequestMethod.GET})
    public Message basinRainfall(@RequestParam String condition) {
        try {
            return consultationService.basinRainfall(queryParams(condition));
        } catch (Exception e) {
            return new Message().error(400, "condition格式错误：" + e.getMessage());
        }
    }

    /** 各电站水文预报结果：独立初始化后按降雨源切换并实时计算。 */
    @RequestMapping(value = "/station-hydrology", method = {RequestMethod.POST, RequestMethod.GET})
    public Message stationHydrology(@RequestParam String condition) {
        try {
            return consultationService.stationHydrology(queryParams(condition));
        } catch (Exception e) {
            return new Message().error(400, "condition格式错误：" + e.getMessage());
        }
    }

    private JSONObject queryParams(String condition) {
        if (condition == null || condition.trim().isEmpty()) {
            throw new IllegalArgumentException("condition不能为空");
        }
        JSONObject envelope = JSONObject.parseObject(condition);
        JSONObject queryParams = envelope.getJSONObject("queryParams");
        return queryParams == null ? envelope : queryParams;
    }
}
