package com.yr.wds.xinyidai.common.cev.flood.agentdata;

import com.yr.wds.xinyidai.common.cev.flood.util.Message;
import org.springframework.stereotype.Service;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;

/** 查询一个电站完整年度的小时、日、旬、月入库流量及同期对比数据。 */
@Service
public class AgentAnnualDataService {
    private final InFlightQuery<Message> inFlight = new InFlightQuery<>();
    private static final String INDICATOR_NAME = "入库流量";
    private static final String UNIT = "m³/s";
    private static final String TIME_PATTERN = "yyyy-MM-dd HH:mm:ss";
    private static final TimeZone BUSINESS_TIME_ZONE = TimeZone.getTimeZone("Asia/Shanghai");

    private final AgentDataRepository stationRepository;
    private final AgentAnnualSeriesRepository seriesRepository;

    public AgentAnnualDataService(AgentDataRepository stationRepository,
                                  AgentAnnualSeriesRepository seriesRepository) {
        this.stationRepository = stationRepository;
        this.seriesRepository = seriesRepository;
    }

    public Message query(String name, Integer year, String type) {
        return inFlight.run(() -> load(name, year, type), name, year, type);
    }

    private Message load(String name, Integer year, String type) {
        String requestedName = requireText(name, "name（电站名称）不能为空");
        int requestedYear = validateYear(year);
        validateType(type);
        AgentStationRow station = resolveStation(requestedName);
        String sensorId = requireText(station.getInflowSensorId(),
                "预报方案中未给" + requestedName + "配置入库流量数据源");

        Map<String, Object> scales = new LinkedHashMap<String, Object>();
        List<String> warnings = new ArrayList<String>();
        String averageSensorId = multiYearSensorId(station.getObjectName());
        if (averageSensorId == null) averageSensorId = multiYearSensorId(requestedName);
        if (averageSensorId == null) warnings.add("该电站未配置多年平均天然入库点号，旬/月多年平均返回null");
        for (Scale scale : Scale.values()) {
            // 四张库表均为后时标：查询边界也必须向后移动一个尺度，才能完整覆盖业务年度。
            Calendar begin = scale.toDatabaseTime(yearStart(requestedYear - 1));
            Calendar end = scale.toDatabaseTime(yearStart(requestedYear + 1));
            List<AgentAnnualValue> rows = seriesRepository.query(
                    scale.tableName, sensorId, begin, end);
            Map<String, Object> scaleResult = buildScaleResult(
                    scale, requestedYear, rows,
                    scale.hasMultiYearAverage() && averageSensorId != null
                            ? seriesRepository.queryMultiYearAverage(
                                    scale == Scale.TEN_DAY ? "DISPATCHGRAPH" : "YAVGFLUX", averageSensorId)
                            : Collections.<Integer, Double>emptyMap(), warnings);
            scales.put(scale.key, scaleResult);
        }

        Map<String, Object> query = new LinkedHashMap<String, Object>();
        query.put("name", requestedName);
        query.put("year", requestedYear);
        query.put("type", INDICATOR_NAME);
        query.put("beginTime", format(yearStart(requestedYear).getTime()));
        query.put("endTimeExclusive", format(yearStart(requestedYear + 1).getTime()));
        query.put("timezone", "Asia/Shanghai");
        query.put("sourceTimeMark", "后时标");
        query.put("responseTimeMark", "业务时标");

        Map<String, Object> stationInfo = new LinkedHashMap<String, Object>();
        stationInfo.put("id", station.getObjectId());
        stationInfo.put("name", requestedName);
        stationInfo.put("sectionName", station.getObjectName());
        stationInfo.put("basinId", station.getParentId());
        stationInfo.put("basinName", station.getBasinName());

        Map<String, Object> indicator = new LinkedHashMap<String, Object>();
        indicator.put("key", "inflow");
        indicator.put("name", INDICATOR_NAME);
        indicator.put("unit", UNIT);
        indicator.put("sensorId", sensorId);
        indicator.put("valueRule", "AVGV优先，AVGV为空时回退V");
        indicator.put("precision", "3位有效数字");

        Message response = new Message().ok(200, "success")
                .addData("query", query)
                .addData("chartTitle", requestedName + requestedYear + "年入库流量同期对比图")
                .addData("station", stationInfo)
                .addData("indicator", indicator)
                .addData("scaleOrder", Arrays.asList("hour", "day", "tenDay", "month"))
                .addData("scales", scales);
        if (!warnings.isEmpty()) response.addData("warnings", warnings);
        return response;
    }

    private Map<String, Object> buildScaleResult(Scale scale, int year,
                                                  List<AgentAnnualValue> rows,
                                                  Map<Integer, Double> averages,
                                                  List<String> warnings) {
        List<AgentAnnualValue> currentRows = new ArrayList<AgentAnnualValue>();
        Map<PeriodKey, AgentAnnualValue> previousByPeriod =
                new LinkedHashMap<PeriodKey, AgentAnnualValue>();
        if (rows != null) {
            for (AgentAnnualValue row : rows) {
                if (row == null || row.getDataTime() == null) continue;
                if (!isWholeTimeMark(row.getDataTime())) continue;
                Calendar time = scale.toBusinessTime(businessCalendar(row.getDataTime()));
                int rowYear = time.get(Calendar.YEAR);
                if (rowYear == year) currentRows.add(row);
                else if (rowYear == year - 1) previousByPeriod.put(new PeriodKey(time), row);
            }
        }
        Collections.sort(currentRows, Comparator.comparingLong(
                value -> value.getDataTime().getTimeInMillis()));

        List<Map<String, Object>> chartData = new ArrayList<Map<String, Object>>();
        int currentValueCount = 0;
        int averageCount = 0;
        int lastYearCount = 0;
        for (AgentAnnualValue current : currentRows) {
            Calendar currentTime = scale.toBusinessTime(businessCalendar(current.getDataTime()));
            AgentAnnualValue previous = previousByPeriod.get(new PeriodKey(currentTime));
            Double value = supplierFlowValue(current);
            int month = currentTime.get(Calendar.MONTH);
            int period = scale == Scale.TEN_DAY
                    ? month * 3 + Math.min((currentTime.get(Calendar.DAY_OF_MONTH) - 1) / 10, 2) + 1
                    : month + 1;
            Double average = supplierPrecision(validValue(averages.get(period)));
            Double lastYearValue = supplierFlowValue(previous);

            Map<String, Object> point = new LinkedHashMap<String, Object>();
            point.put("time", format(currentTime.getTime()));
            point.put("period", scale.periodLabel(currentTime));
            point.put("value", value);
            if (scale.hasMultiYearAverage()) point.put("multiYearAverage", average);
            point.put("lastYearValue", lastYearValue);
            point.put("lastYearTime", previous == null
                    ? null : format(scale.toBusinessTime(
                            businessCalendar(previous.getDataTime())).getTime()));
            chartData.add(point);
            if (value != null) currentValueCount++;
            if (average != null) averageCount++;
            if (lastYearValue != null) lastYearCount++;
        }

        if (chartData.isEmpty()) warnings.add(scale.displayName + "尺度查询年度内暂无数据");
        else {
            if (chartData.size() < scale.expectedCount(year)) {
                warnings.add(scale.displayName + "尺度年度数据不完整，实际返回"
                        + chartData.size() + "条，理论应有" + scale.expectedCount(year) + "条");
            }
            if (scale.hasMultiYearAverage() && averageCount < chartData.size()) {
                warnings.add(scale.displayName + "尺度部分时段缺少多年平均值");
            }
            if (lastYearCount < chartData.size()) {
                warnings.add(scale.displayName + "尺度部分时段缺少去年同期值");
            }
        }

        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("key", scale.key);
        result.put("name", scale.displayName);
        result.put("sourceTable", scale.tableName);
        result.put("sourceTimeMark", "后时标");
        result.put("responseTimeMark", "业务时标");
        result.put("unit", UNIT);
        result.put("tableHeader", tableHeader(year, scale.hasMultiYearAverage()));
        result.put("chartSeries", chartSeries(year, scale.hasMultiYearAverage()));
        result.put("chartData", chartData);
        Map<String, Object> summary = new LinkedHashMap<String, Object>();
        summary.put("rowCount", chartData.size());
        summary.put("valueCount", currentValueCount);
        if (scale.hasMultiYearAverage()) summary.put("multiYearAverageCount", averageCount);
        summary.put("lastYearValueCount", lastYearCount);
        summary.put("expectedPeriodCount", scale.expectedCount(year));
        result.put("summary", summary);
        return result;
    }

    private List<Map<String, Object>> tableHeader(int year, boolean includeAverage) {
        List<Map<String, Object>> headers = new ArrayList<Map<String, Object>>();
        headers.add(header("time", "时间", "time", ""));
        headers.add(header("value", year + "年入库流量", "flow", UNIT));
        if (includeAverage) headers.add(header("multiYearAverage", "多年平均", "flow", UNIT));
        headers.add(header("lastYearValue", (year - 1) + "年同期", "flow", UNIT));
        return headers;
    }

    private List<Map<String, Object>> chartSeries(int year, boolean includeAverage) {
        List<Map<String, Object>> series = new ArrayList<Map<String, Object>>();
        series.add(series("value", year + "年入库流量"));
        if (includeAverage) series.add(series("multiYearAverage", "多年平均"));
        series.add(series("lastYearValue", (year - 1) + "年同期"));
        return series;
    }

    private Map<String, Object> header(String prop, String label, String type, String unit) {
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("prop", prop);
        result.put("label", label);
        result.put("type", type);
        result.put("unit", unit);
        return result;
    }

    private Map<String, Object> series(String key, String name) {
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("key", key);
        result.put("name", name);
        result.put("unit", UNIT);
        result.put("type", "line");
        result.put("yAxis", "left");
        return result;
    }

    private AgentStationRow resolveStation(String name) {
        List<AgentStationRow> stations = stationRepository.findInflowStationByName(name);
        if (stations == null || stations.isEmpty()) {
            throw new IllegalArgumentException("未找到电站：" + name);
        }
        if (stations.size() > 1) {
            throw new IllegalArgumentException("电站名称不唯一，请使用系统中的完整电站名称：" + name);
        }
        return stations.get(0);
    }

    /** 生产口径：多年均值使用人工修正天然入库点号，不能使用实测flowid或AVGV。 */
    static String multiYearSensorId(String name) {
        if (name == null) return null;
        String station = name.trim().replace("电站", "").replace("水库", "").replace("入库", "");
        switch (station) {
            case "木绒": case "两河口": return "300020462000390601";
            case "长海": case "杨房沟": return "300020862000390601";
            case "锦西": case "锦屏一级": return "300020962000390601";
            case "锦东": case "锦屏二级": return "300021062000390601";
            case "官地": return "300021162000390601";
            case "二滩": return "300021262000390601";
            case "若水": case "桐子林": return "300021362000390601";
            default: return null;
        }
    }

    private int validateYear(Integer year) {
        if (year == null) throw new IllegalArgumentException("year（年份）不能为空");
        int currentYear = Calendar.getInstance(BUSINESS_TIME_ZONE).get(Calendar.YEAR);
        if (year < 1901 || year > currentYear) {
            throw new IllegalArgumentException("year只允许1901到" + currentYear + "之间的整数");
        }
        return year;
    }

    private void validateType(String type) {
        String normalized = requireText(type, "type（指标类型）不能为空")
                .replace("实际", "").replace("实测", "").replace("历史", "").trim();
        if (!INDICATOR_NAME.equals(normalized) && !"入库".equals(normalized)) {
            throw new IllegalArgumentException("当前年度接口只支持type=入库流量");
        }
    }

    private Calendar yearStart(int year) {
        Calendar result = Calendar.getInstance(BUSINESS_TIME_ZONE, Locale.CHINA);
        result.clear();
        result.set(Calendar.YEAR, year);
        result.set(Calendar.MONTH, Calendar.JANUARY);
        result.set(Calendar.DAY_OF_MONTH, 1);
        return result;
    }

    private Calendar businessCalendar(Calendar source) {
        Calendar result = Calendar.getInstance(BUSINESS_TIME_ZONE, Locale.CHINA);
        result.setTimeInMillis(source.getTimeInMillis());
        return result;
    }

    private Double validValue(Double value) {
        if (value == null || value.isNaN() || value.isInfinite() || value.doubleValue() == -99D) {
            return null;
        }
        return value;
    }

    /** 供应商历史流量取值：AVGV有字段值时优先使用，否则回退V。 */
    private Double supplierFlowValue(AgentAnnualValue row) {
        if (row == null) return null;
        Double selected = row.getAverageValue() != null
                ? validValue(row.getAverageValue()) : validValue(row.getValue());
        return supplierPrecision(selected);
    }

    /** 对齐供应商 DataTransferUtil.doubleFormatValid(value, 3) 的三位有效数字。 */
    private Double supplierPrecision(Double value) {
        if (value == null || value.doubleValue() == 0D) return value;
        int digits = (int) Math.ceil(Math.log10(Math.abs(value)));
        int power = 3 - digits;
        double magnitude = Math.pow(10D, power);
        return Math.round(value * magnitude) / magnitude;
    }

    /** 供应商读取历史表时会剔除分、秒、毫秒不为0的记录。 */
    private boolean isWholeTimeMark(Calendar time) {
        return time.get(Calendar.MINUTE) == 0
                && time.get(Calendar.SECOND) == 0
                && time.get(Calendar.MILLISECOND) == 0;
    }

    private String format(Date date) {
        SimpleDateFormat formatter = new SimpleDateFormat(TIME_PATTERN, Locale.CHINA);
        formatter.setTimeZone(BUSINESS_TIME_ZONE);
        return formatter.format(date);
    }

    private String requireText(String value, String message) {
        if (value == null || value.trim().isEmpty()) throw new IllegalArgumentException(message);
        return value.trim();
    }

    private enum Scale {
        HOUR("hour", "小时", "HOURDB") {
            @Override int expectedCount(int year) { return leapYear(year) ? 8784 : 8760; }
            @Override String periodLabel(Calendar time) { return formatLabel(time, "yyyy-MM-dd HH时"); }
            @Override Calendar shift(Calendar time, int amount) {
                return calendarAdd(time, Calendar.HOUR_OF_DAY, amount);
            }
        },
        DAY("day", "日", "DAYDB") {
            @Override int expectedCount(int year) { return leapYear(year) ? 366 : 365; }
            @Override String periodLabel(Calendar time) { return formatLabel(time, "yyyy-MM-dd"); }
            @Override Calendar shift(Calendar time, int amount) {
                return calendarAdd(time, Calendar.DAY_OF_MONTH, amount);
            }
        },
        TEN_DAY("tenDay", "旬", "DAY10DB") {
            @Override int expectedCount(int year) { return 36; }
            @Override String periodLabel(Calendar time) {
                int day = time.get(Calendar.DAY_OF_MONTH);
                return formatLabel(time, "yyyy-MM") + (day <= 10 ? "上旬" : day <= 20 ? "中旬" : "下旬");
            }
            @Override Calendar shift(Calendar time, int amount) {
                return tenDayAdd(time, amount);
            }
        },
        MONTH("month", "月", "MONTHDB") {
            @Override int expectedCount(int year) { return 12; }
            @Override String periodLabel(Calendar time) { return formatLabel(time, "yyyy-MM"); }
            @Override Calendar shift(Calendar time, int amount) {
                return calendarAdd(time, Calendar.MONTH, amount);
            }
        };

        private final String key;
        private final String displayName;
        private final String tableName;

        Scale(String key, String displayName, String tableName) {
            this.key = key;
            this.displayName = displayName;
            this.tableName = tableName;
        }

        Calendar toDatabaseTime(Calendar businessTime) {
            return shift(businessTime, 1);
        }

        boolean hasMultiYearAverage() { return this == TEN_DAY || this == MONTH; }

        Calendar toBusinessTime(Calendar databaseTime) {
            return shift(databaseTime, -1);
        }

        abstract int expectedCount(int year);
        abstract String periodLabel(Calendar time);
        abstract Calendar shift(Calendar time, int amount);

        static Calendar calendarAdd(Calendar source, int field, int amount) {
            Calendar result = (Calendar) source.clone();
            result.add(field, amount);
            return result;
        }

        /** 与供应商 RSTime.add(..., RSXun, +/-1) 一致，旬边界固定为每月1、11、21日。 */
        static Calendar tenDayAdd(Calendar source, int amount) {
            if (amount != 1 && amount != -1) {
                throw new IllegalArgumentException("旬时标只支持前后移动一个旬");
            }
            Calendar result = Calendar.getInstance(BUSINESS_TIME_ZONE, Locale.CHINA);
            result.clear();
            result.set(Calendar.YEAR, source.get(Calendar.YEAR));
            result.set(Calendar.MONTH, source.get(Calendar.MONTH));
            int day = source.get(Calendar.DAY_OF_MONTH);
            result.set(Calendar.DAY_OF_MONTH, day <= 10 ? 1 : day <= 20 ? 11 : 21);
            if (amount > 0) {
                if (result.get(Calendar.DAY_OF_MONTH) == 1) result.set(Calendar.DAY_OF_MONTH, 11);
                else if (result.get(Calendar.DAY_OF_MONTH) == 11) result.set(Calendar.DAY_OF_MONTH, 21);
                else {
                    result.set(Calendar.DAY_OF_MONTH, 1);
                    result.add(Calendar.MONTH, 1);
                }
            } else {
                if (result.get(Calendar.DAY_OF_MONTH) == 21) result.set(Calendar.DAY_OF_MONTH, 11);
                else if (result.get(Calendar.DAY_OF_MONTH) == 11) result.set(Calendar.DAY_OF_MONTH, 1);
                else {
                    result.add(Calendar.MONTH, -1);
                    result.set(Calendar.DAY_OF_MONTH, 21);
                }
            }
            return result;
        }

        static boolean leapYear(int year) {
            return year % 400 == 0 || (year % 4 == 0 && year % 100 != 0);
        }

        static String formatLabel(Calendar time, String pattern) {
            SimpleDateFormat formatter = new SimpleDateFormat(pattern, Locale.CHINA);
            formatter.setTimeZone(BUSINESS_TIME_ZONE);
            return formatter.format(time.getTime());
        }
    }

    /** 去年同期按月、日、时、分、秒对齐；闰年2月29日无对应记录时返回 null。 */
    private static final class PeriodKey {
        private final int month;
        private final int day;
        private final int hour;
        private final int minute;
        private final int second;

        private PeriodKey(Calendar time) {
            this.month = time.get(Calendar.MONTH);
            this.day = time.get(Calendar.DAY_OF_MONTH);
            this.hour = time.get(Calendar.HOUR_OF_DAY);
            this.minute = time.get(Calendar.MINUTE);
            this.second = time.get(Calendar.SECOND);
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof PeriodKey)) return false;
            PeriodKey that = (PeriodKey) other;
            return month == that.month && day == that.day && hour == that.hour
                    && minute == that.minute && second == that.second;
        }

        @Override
        public int hashCode() {
            int result = month;
            result = 31 * result + day;
            result = 31 * result + hour;
            result = 31 * result + minute;
            result = 31 * result + second;
            return result;
        }
    }
}
