package com.yr.wds.xinyidai.common.cev.flood.agentdata;

import com.yr.wds.xinyidai.common.cev.flood.agentdata.AgentRainfallConfiguration.RainSource;
import com.yr.wds.xinyidai.common.cev.flood.agentdata.AgentRainfallConfiguration.Target;
import com.yr.wds.xinyidai.common.cev.flood.util.Message;
import org.springframework.stereotype.Service;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** 未来面雨量智能体接口：数值完全由供应商 HFWebService 返回。 */
@Service
public class AgentForecastRainfallService {
    private final InFlightQuery<Message> inFlight = new InFlightQuery<>();
    private static final String TIME_PATTERN = "yyyy-MM-dd HH:mm:ss";
    private final AgentSupplierRainfallGateway supplierGateway;
    private final AgentRainfallConfiguration configuration;

    public AgentForecastRainfallService(AgentSupplierRainfallGateway supplierGateway,
                                        AgentRainfallConfiguration configuration) {
        this.supplierGateway = supplierGateway;
        this.configuration = configuration;
    }

    public Message query(Integer day, String name, String type, String rainSourceName) {
        return inFlight.run(() -> load(day, name, type, rainSourceName), day, name, type, rainSourceName);
    }

    private Message load(Integer day, String name, String type, String rainSourceName) {
        ForecastScale scale = ForecastScale.resolve(day);
        RainSource rainSource = configuration.resolveRainSource(rainSourceName, scale.days);
        AgentCascadeRainfallRange cascadeRange = resolveForecastRange(type, name);
        Target target = cascadeRange == null
                ? configuration.resolveSupplierTarget(type, name, scale.schemeTimeType)
                : null;
        List<AgentSupplierRainfallPoint> supplierPoints = cascadeRange == null
                ? supplierGateway.query(scale.days, scale.schemeName, target, rainSource.getName())
                : supplierGateway.queryCascadeInterval(scale.days, scale.schemeName,
                        "雅砻江流域", cascadeRange, rainSource.getName());

        List<Map<String, Object>> chartData = new ArrayList<Map<String, Object>>();
        if (supplierPoints != null) {
            SimpleDateFormat formatter = new SimpleDateFormat(TIME_PATTERN, Locale.CHINA);
            for (AgentSupplierRainfallPoint supplierPoint : supplierPoints) {
                Map<String, Object> point = new LinkedHashMap<String, Object>();
                point.put("time", formatter.format(supplierPoint.getTime().getTime()));
                point.put("value", supplierPoint.getValue());
                chartData.add(point);
            }
        }

        Message response = new Message().ok(200, "success")
                .addData("chartTitle", (cascadeRange == null ? target.getName() : cascadeRange.getName())
                        + "未来" + scale.days + "天"
                        + (cascadeRange == null ? target.getType() : "区间面雨量") + "图")
                .addData("unit", "mm")
                .addData("chartType", "bar")
                .addData("chartData", chartData);
        if (chartData.isEmpty()) {
            List<String> warnings = new ArrayList<String>();
            warnings.add("供应商未返回查询时段内的未来面雨量数据");
            response.addData("warnings", warnings);
        }
        return response;
    }

    private boolean supportsCascadeInterval(String type) {
        if (type == null) return false;
        String normalized = type.trim().replace("未来", "").replace("预报", "");
        return normalized.contains("雨量") && !normalized.contains("流域");
    }

    private AgentCascadeRainfallRange resolveForecastRange(String type, String name) {
        if (type != null) {
            String normalized = type.trim().replace("未来", "").replace("预报", "");
            if ("面雨量".equals(normalized) || "区间面雨量".equals(normalized)
                    || "流域面雨量".equals(normalized)) {
                AgentCascadeRainfallRange first = AgentCascadeRainfallRange.resolveFirstStationAbove(name);
                if (first != null) return first;
            }
        }
        return supportsCascadeInterval(type) ? AgentCascadeRainfallRange.resolve(name) : null;
    }

    private static final class ForecastScale {
        private final int days;
        private final String schemeName;
        private final String schemeTimeType;

        private ForecastScale(int days, String schemeName, String schemeTimeType) {
            this.days = days;
            this.schemeName = schemeName;
            this.schemeTimeType = schemeTimeType;
        }

        private static ForecastScale resolve(Integer day) {
            if (day == null) throw new IllegalArgumentException("day（未来天数）不能为空");
            if (day < 1) throw new IllegalArgumentException("day（未来天数）必须大于0");
            if (day <= 10) return new ForecastScale(day, "小时", "RSHour");
            return new ForecastScale(day, "日", "RSDay");
        }
    }
}
