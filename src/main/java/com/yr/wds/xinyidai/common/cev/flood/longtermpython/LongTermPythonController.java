package com.yr.wds.xinyidai.common.cev.flood.longtermpython;

import com.yr.wds.xinyidai.common.cev.flood.util.Message;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import javax.servlet.http.HttpServletRequest;

/** Separate API surface; legacy longTerm_* dispatch is untouched. */
@RestController
@RequestMapping("/forecast/long-term-python")
public class LongTermPythonController {
    private final LongTermPythonService service;
    private final LongTermPythonResultStore store;

    public LongTermPythonController(LongTermPythonService service, LongTermPythonResultStore store) {
        this.service = service; this.store = store;
    }

    @GetMapping("/options")
    public Message options() { return ok("options", service.options()); }

    @PostMapping("/calculate")
    public Message calculate(@RequestBody Map<String, Object> request) {
        try {
            if (request == null) throw new IllegalArgumentException("请求不能为空");
            String stationId = text(request.get("stationId"));
            String start = text(request.get("forecastStart"));
            String timeType = text(request.get("timeType"));
            if (!"month".equals(timeType)) throw new IllegalArgumentException("当前模型只支持month月尺度");
            int horizon = Integer.parseInt(text(request.get("horizonMonths")));
            return ok("result", store.draft(service.calculate(stationId, start, horizon)));
        } catch (NumberFormatException ex) { return new Message().error(400, "horizonMonths必须是12"); }
        catch (IllegalArgumentException ex) { return new Message().error(400, ex.getMessage()); }
        catch (Exception ex) { return new Message().error(500, ex.getMessage()); }
    }

    @PostMapping("/results")
    public Message save(@RequestBody Map<String, Object> request, HttpServletRequest servletRequest) {
        try {
            String user = servletRequest.getRemoteUser();
            if (user == null || user.trim().isEmpty()) user = text(request == null ? null : request.get("forecaster"));
            return ok("result", store.save(text(request == null ? null : request.get("calculationId")),
                    user == null || user.trim().isEmpty() ? "未识别用户" : user));
        }
        catch (IllegalArgumentException ex) { return new Message().error(400, ex.getMessage()); }
        catch (Exception ex) { return new Message().error(500, ex.getMessage()); }
    }

    @GetMapping("/results")
    public Message list(@RequestParam(required = false) String stationId,
                        @RequestParam(required = false) String forecastStart,
                        @RequestParam(required = false) String forecaster,
                        @RequestParam(required = false) String searchTimeType,
                        @RequestParam(required = false) String dateStart,
                        @RequestParam(required = false) String dateEnd,
                        @RequestParam(defaultValue = "1") int page,
                        @RequestParam(defaultValue = "20") int pageSize) {
        try { return ok("results", store.list(stationId, forecastStart, forecaster, searchTimeType, dateStart, dateEnd, page, pageSize)); }
        catch (IllegalArgumentException ex) { return new Message().error(400, ex.getMessage()); }
        catch (Exception ex) { return new Message().error(500, ex.getMessage()); }
    }

    @GetMapping("/results/{id}")
    public Message detail(@PathVariable String id) {
        try { return ok("result", store.detail(id)); }
        catch (IllegalArgumentException ex) { return new Message().error(400, ex.getMessage()); }
        catch (Exception ex) { return new Message().error(500, ex.getMessage()); }
    }

    @DeleteMapping("/results/{id}")
    public Message delete(@PathVariable String id) {
        try { return ok("deleted", store.delete(id)); }
        catch (IllegalArgumentException ex) { return new Message().error(400, ex.getMessage()); }
        catch (Exception ex) { return new Message().error(500, ex.getMessage()); }
    }

    private static String text(Object value) { return value == null ? "" : String.valueOf(value).trim(); }
    private static Message ok(String key, Object value) { return new Message().ok(200, "success").addData(key, value); }
}
