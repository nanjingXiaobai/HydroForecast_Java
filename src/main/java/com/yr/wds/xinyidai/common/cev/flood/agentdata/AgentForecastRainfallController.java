package com.yr.wds.xinyidai.common.cev.flood.agentdata;

import com.yr.wds.xinyidai.common.cev.flood.util.Message;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 面向智能体的无会话未来流域/区间面雨量接口。 */
@CrossOrigin(originPatterns = "*")
@RestController
@RequestMapping("/agent/data")
public class AgentForecastRainfallController {
    private final AgentForecastRainfallService service;

    public AgentForecastRainfallController(AgentForecastRainfallService service) {
        this.service = service;
    }

    @RequestMapping(value = "/forecast-rainfall", method = {RequestMethod.GET, RequestMethod.POST})
    public Message query(@RequestParam Integer day,
                         @RequestParam String name,
                         @RequestParam String type,
                         @RequestParam(required = false) String rainSource) {
        try {
            return service.query(day, name, type, rainSource);
        } catch (IllegalArgumentException ex) {
            return new Message().error(400, ex.getMessage());
        } catch (Exception ex) {
            return new Message().error(500, "未来面雨量查询失败：" + rootMessage(ex));
        }
    }

    private String rootMessage(Throwable throwable) {
        Throwable current = throwable;
        while (current.getCause() != null) current = current.getCause();
        String message = current.getMessage();
        return message == null || message.trim().isEmpty()
                ? current.getClass().getSimpleName() : message;
    }
}
