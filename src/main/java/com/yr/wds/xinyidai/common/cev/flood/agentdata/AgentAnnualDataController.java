package com.yr.wds.xinyidai.common.cev.flood.agentdata;

import com.yr.wds.xinyidai.common.cev.flood.util.Message;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 面向智能体的年度多尺度入库流量查询接口。 */
@CrossOrigin(originPatterns = "*")
@RestController
@RequestMapping("/agent/data")
public class AgentAnnualDataController {
    private final AgentAnnualDataService service;

    public AgentAnnualDataController(AgentAnnualDataService service) {
        this.service = service;
    }

    @RequestMapping(value = "/annual-query", method = {RequestMethod.GET, RequestMethod.POST})
    public Message query(@RequestParam String name,
                         @RequestParam Integer year,
                         @RequestParam String type) {
        try {
            return service.query(name, year, type);
        } catch (IllegalArgumentException ex) {
            return new Message().error(400, ex.getMessage());
        } catch (Exception ex) {
            return new Message().error(500, "年度水情数据查询失败：" + rootMessage(ex));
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
