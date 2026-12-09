package com.yr.wds.xinyidai.common.cev.flood.chongqingdatang.latestforecast;

import com.alibaba.fastjson.JSONObject;
import com.nari.slsd.hydro.backend.unified.base.util.RSTime.RSTimeType;
import com.nari.slsd.hydro.backend.unified.constant.EnumConstant.HFForeResType;
import com.nari.slsd.hydro.backend.unified.constant.EnumConstant.HFForeType;
import com.nari.slsd.hydro.backend.unified.dobj.ADXLD;
import com.nari.slsd.hydro.backend.unified.dobj.HFIdx;
import com.yr.wds.xinyidai.common.cev.flood.util.Message;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.time.temporal.ChronoUnit;
import java.util.*;

/** 已保存成果的最新24小时只读投影；不计算、不保存、不切换原会话方案。 */
@Service
public class LatestForecastService {
    private static final Logger LOG = LoggerFactory.getLogger(LatestForecastService.class);
    static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss")
            .withResolverStyle(ResolverStyle.STRICT);
    private final LatestForecastDataSource source;
    private final Clock clock;

    @Autowired
    public LatestForecastService(LatestForecastDataSource source) { this(source, Clock.system(ZONE)); }
    LatestForecastService(LatestForecastDataSource source, Clock clock) { this.source = source; this.clock = clock; }

    public Message overview(JSONObject params) {
        try {
            String code = required(params, "sequenceCode"), object = required(params, "foreObjName"),
                    station = required(params, "stationName");
            String user = optional(params, "userName"), scheme = optional(params, "fanAn");
            if (user.isEmpty() != scheme.isEmpty()) throw new IllegalArgumentException("userName和fanAn必须同时传入");
            int history = historyHours(params);
            LocalDateTime now = LocalDateTime.now(clock.withZone(ZONE)).truncatedTo(ChronoUnit.SECONDS);
            LocalDateTime start = optional(params, "referenceTime").isEmpty()
                    ? now.truncatedTo(ChronoUnit.HOURS) : parse(required(params, "referenceTime"));
            if (start.getMinute() != 0 || start.getSecond() != 0)
                throw new IllegalArgumentException("referenceTime必须为整点，格式yyyy-MM-dd HH:mm:ss");
            if (start.isAfter(now)) throw new IllegalArgumentException("referenceTime不能晚于当前时间");
            // 回看按指定整点截止；实时查询按当前秒截止，避免漏掉本小时刚制作的方案。
            LocalDateTime cutoff = optional(params, "referenceTime").isEmpty() ? now : start;
            HFIdx plan = source.latest(code, object, station, calendar(cutoff));
            if (plan != null) validatePlan(plan);
            Map<String, ADXLD> saved = plan == null ? Collections.emptyMap() : index(source.points(plan), plan);
            Map<String, Double> observed = Collections.emptyMap();
            List<String> warnings = new ArrayList<>();
            String observedStatus = "NOT_REQUESTED";
            if (!user.isEmpty()) {
                try {
                    observed = source.observed(user, scheme, object, station);
                    if (observed == null) throw new IllegalStateException("实测降雨读取失败");
                    observedStatus = "AVAILABLE";
                } catch (Exception e) {
                    LOG.warn("重庆大唐实测降雨读取失败，电站={}", station, e);
                    observedStatus = "UNAVAILABLE";
                    warnings.add("实测降雨不可用，请检查原预报会话初始化、1小时时段及断面配置；不会以0补齐");
                }
            } else warnings.add("未传userName和fanAn，仅返回预报；同图实测需使用原页面已初始化会话");

            List<Map<String, Object>> rows = new ArrayList<>();
            List<String> times = new ArrayList<>();
            List<Double> realSeries = new ArrayList<>(), forecastSeries = new ArrayList<>();
            BigDecimal sum = BigDecimal.ZERO;
            Double peak = null;
            String peakTime = null;
            int rainCount = 0, flowCount = 0, observedCount = 0;
            for (int hour = -history + 1; hour <= 24; hour++) {
                String time = format(start.plusHours(hour));
                ADXLD point = hour > 0 ? saved.get(time) : null;
                Double rain = point == null ? null : number(point.getFp());
                Double flow = point == null ? null : number(point.getD());
                Double real = hour <= 0 ? number(observed.get(time)) : null;
                if (real != null) observedCount++;
                if (rain != null) { sum = sum.add(BigDecimal.valueOf(rain)); rainCount++; }
                if (flow != null) {
                    flowCount++;
                    if (peak == null || flow > peak) { peak = flow; peakTime = time; }
                }
                times.add(time); realSeries.add(real); forecastSeries.add(rain);
                rows.add(map("Time", time, "observedRainfall", real, "forecastRainfall", rain,
                        "forecastInflow", flow, "period", hour <= 0 ? "HISTORY" : "FORECAST"));
            }
            if ("AVAILABLE".equals(observedStatus)) observedStatus = observedCount == history ? "COMPLETE"
                    : observedCount == 0 ? "EMPTY" : "PARTIAL";
            if (observedCount < history && !"NOT_REQUESTED".equals(observedStatus)
                    && !"UNAVAILABLE".equals(observedStatus)) warnings.add("实测会话未覆盖完整历史窗口，缺测保留null");
            String status = plan == null ? "NO_SAVED_PLAN" : rainCount == 24 && flowCount == 24 ? "COMPLETE"
                    : saved.isEmpty() ? "EMPTY_RESULT" : rainCount == 0 && flowCount == 0 ? "NO_WINDOW_DATA" : "PARTIAL";
            if (!"COMPLETE".equals(status)) warnings.add("最新成果未完整覆盖未来24小时；不回退旧方案、不拼接其他批次，缺项标签显示--");
            Map<String, Object> context = map("sequenceCode", code, "foreObjName", object, "stationName", station,
                    "referenceTime", format(start), "selectionCutoff", format(cutoff),
                    "forecastEndTime", format(start.plusHours(24)), "historyBeginTime", format(start.minusHours(history)),
                    "historyHours", history, "forecastHours", 24, "timeStepHours", 1, "timezone", ZONE.getId(),
                    "intervalConvention", "(start,end]", "peakScope", "FUTURE_24H");
            return new Message().ok(666, "success")
                    .addData("context", context).addData("plan", plan == null ? null : planInfo(plan))
                    .addData("summary", map("schemeName", plan == null ? null : name(plan),
                            "rainfall24h", rainCount == 24 ? rounded(sum) : null,
                            "inflowPeak", flowCount == 24 ? peak : null,
                            "inflowPeakTime", flowCount == 24 ? peakTime : null,
                            "rainfallUnit", "mm", "inflowUnit", "m³/s"))
                    .addData("rainfallProcess", map("tableHeader", headers(), "tableData", rows,
                            "xAxis", times, "observedRainfall", realSeries, "forecastRainfall", forecastSeries))
                    .addData("quality", map("status", status, "forecastRainfallCount", rainCount,
                            "forecastInflowCount", flowCount, "expectedForecastCount", 24,
                            "observedStatus", observedStatus, "observedCount", observedCount,
                            "observedSource", "CURRENT_SESSION_OUTSECTION_AREA_RAIN", "warnings", warnings));
        } catch (IllegalArgumentException e) { return new Message().error(400, e.getMessage()); }
        catch (Exception e) {
            LOG.error("重庆大唐最新24小时成果查询失败", e);
            return new Message().error(500, "最新24小时成果查询失败，请联系后端检查日志");
        }
    }

    public Message detail(JSONObject params) {
        try {
            HFIdx plan = source.exact(required(params, "sequenceCode"), required(params, "foreObjName"),
                    required(params, "stationName"), calendar(parse(required(params, "ybt"))),
                    calendar(parse(required(params, "ybdt"))));
            if (plan == null) return new Message().error(404, "指定已保存成果不存在或已删除，请刷新概览");
            validatePlan(plan);
            List<Map<String, Object>> rows = new ArrayList<>();
            for (Map.Entry<String, ADXLD> entry : index(source.points(plan), plan).entrySet()) {
                rows.add(map("Time", entry.getKey(), "forecastRainfall", number(entry.getValue().getFp()),
                        "forecastInflow", number(entry.getValue().getD())));
            }
            return new Message().ok(666, "success").addData("plan", planInfo(plan))
                    .addData("tableHeader", Arrays.asList(header("Time", "时间", "time", ""),
                            header("forecastRainfall", "预报降雨", "rain", "mm"),
                            header("forecastInflow", "预报入库流量", "flow", "m³/s")))
                    .addData("tableData", rows);
        } catch (IllegalArgumentException e) { return new Message().error(400, e.getMessage()); }
        catch (Exception e) {
            LOG.error("重庆大唐已保存方案明细查询失败", e);
            return new Message().error(500, "方案明细查询失败，请联系后端检查日志");
        }
    }

    private static void validatePlan(HFIdx plan) {
        // 供应商枚举依赖原HFWebService初始化的语言资源，不能在本Bean静态初始化时抢先加载。
        Set<HFForeResType> inflowResults = EnumSet.of(HFForeResType.m_QCal,
                HFForeResType.m_RCQCal, HFForeResType.m_FPAvgQCal, HFForeResType.m_FPAvgRCQCal,
                HFForeResType.m_FPMaxQCal, HFForeResType.m_FPMaxRCQCal,
                HFForeResType.m_FPMinQCal, HFForeResType.m_FPMinRCQCal, HFForeResType.forecastQSer);
        if (plan.getForecastType() != HFForeType.getValue(HFForeType.inflow)
                || !inflowResults.contains(HFForeResType.getForeResTypeByValue(plan.getResType())))
            throw new IllegalArgumentException("sequenceCode必须对应入库流量成果，不能使用区间流量、出库流量或水位点号");
        if (!Objects.equals(plan.getTimetype(), RSTimeType.getTimeTypeVal(RSTimeType.RSHour)) || plan.getTimespan() != 1)
            throw new IllegalArgumentException("本接口要求1小时已保存成果，不对多小时/日/月成果进行虚假小时拆分");
    }

    private static Map<String, ADXLD> index(List<ADXLD> points, HFIdx plan) {
        if (points == null) throw new IllegalStateException("成果过程读取失败");
        Map<String, ADXLD> result = new TreeMap<>();
        for (ADXLD point : points) {
            if (point == null || point.getDt() == null || !Objects.equals(point.getAdid(), plan.getAdid())
                    || !sameTime(point.getT(), plan.getYbt()) || !sameTime(point.getYbdt(), plan.getYbdt()))
                throw new IllegalStateException("成果过程键与方案索引不一致");
            String time = format(point.getDt());
            if (result.put(time, point) != null) throw new IllegalStateException("成果存在重复时刻，不能可靠统计");
        }
        return result;
    }

    private static boolean sameTime(Calendar a, Calendar b) {
        return a != null && b != null && a.getTimeInMillis() == b.getTimeInMillis();
    }

    private static Map<String, Object> planInfo(HFIdx plan) {
        Map<String, Object> key = map("sequenceCode", plan.getAdid(), "foreObjName", plan.getForeObjName(),
                "stationName", plan.getSecName(), "ybt", format(plan.getYbt()), "ybdt", format(plan.getYbdt()));
        return map("sequenceCode", plan.getAdid(), "schemeName", name(plan), "modelName", plan.getModelName(),
                "forecaster", plan.getYbr(), "foreObjName", plan.getForeObjName(), "stationName", plan.getSecName(),
                "basisTime", format(plan.getYbt()), "makeTime", format(plan.getYbdt()), "planKey", key,
                "detailRequest", map("url", "/forecast/consultation/latest-forecast/plan-detail", "method", "POST",
                        "condition", map("queryParams", key)));
    }

    private static String name(HFIdx plan) {
        return plan.getSchname() == null || plan.getSchname().trim().isEmpty() ? plan.getModelName() : plan.getSchname();
    }
    private static List<Map<String, Object>> headers() {
        return Arrays.asList(header("Time", "时间", "time", ""), header("observedRainfall", "实测降雨", "rain", "mm"),
                header("forecastRainfall", "预报降雨", "rain", "mm"), header("forecastInflow", "预报入库流量", "flow", "m³/s"));
    }
    private static Map<String, Object> header(String prop, String label, String type, String unit) {
        return map("prop", prop, "label", label, "type", type, "unit", unit);
    }
    static Map<String, Object> map(Object... values) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (int i = 0; i < values.length; i += 2) result.put((String) values[i], values[i + 1]);
        return result;
    }
    private static int historyHours(JSONObject params) {
        String value = optional(params, "historyHours");
        if (value.isEmpty()) return 24;
        if (!value.matches("[0-9]{1,3}")) throw new IllegalArgumentException("historyHours必须为1到168的整数");
        int hours = Integer.parseInt(value);
        if (hours < 1 || hours > 168) throw new IllegalArgumentException("historyHours必须为1到168的整数");
        return hours;
    }
    private static String required(JSONObject params, String key) {
        String value = optional(params, key);
        if (value.isEmpty()) throw new IllegalArgumentException(key + "不能为空");
        if (value.length() > 200) throw new IllegalArgumentException(key + "长度不能超过200");
        return value;
    }
    private static String optional(JSONObject params, String key) {
        return params == null || params.get(key) == null ? "" : String.valueOf(params.get(key)).trim();
    }
    static LocalDateTime parse(String value) {
        try { return LocalDateTime.parse(value, TIME); }
        catch (RuntimeException e) { throw new IllegalArgumentException("时间格式必须为yyyy-MM-dd HH:mm:ss且日期有效"); }
    }
    static Calendar calendar(LocalDateTime time) { return GregorianCalendar.from(time.atZone(ZONE)); }
    static String format(Calendar time) {
        return time == null ? null : format(LocalDateTime.ofInstant(time.toInstant(), ZONE));
    }
    private static String format(LocalDateTime time) { return TIME.format(time); }
    static Double number(Object value) {
        if (value == null) return null;
        try {
            double number = Double.parseDouble(value.toString());
            return Double.isFinite(number) && number >= 0 ? number : null;
        } catch (NumberFormatException e) { return null; }
    }
    private static double rounded(BigDecimal value) { return value.setScale(1, RoundingMode.HALF_UP).doubleValue(); }
}
