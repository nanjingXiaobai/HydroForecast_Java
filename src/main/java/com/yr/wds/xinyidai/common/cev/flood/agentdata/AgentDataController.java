package com.yr.wds.xinyidai.common.cev.flood.agentdata;

import com.yr.wds.xinyidai.common.cev.flood.util.Message;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 面向智能体的轻量、无会话水情查询接口。 */
@CrossOrigin(originPatterns = "*")
@RestController
@RequestMapping("/agent/data")
public class AgentDataController {
    private final AgentDataService service;

    public AgentDataController(AgentDataService service) {
        this.service = service;
    }

    @RequestMapping(value = "/query", method = {RequestMethod.GET, RequestMethod.POST})
    public Message query(@RequestParam Integer day,
                         @RequestParam String name,
                         @RequestParam String type) {
        try {
            return service.query(day, name, type);
        } catch (IllegalArgumentException ex) {
            return new Message().error(400, ex.getMessage());
        } catch (Exception ex) {
            return new Message().error(500, "水情数据查询失败：" + rootMessage(ex));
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
