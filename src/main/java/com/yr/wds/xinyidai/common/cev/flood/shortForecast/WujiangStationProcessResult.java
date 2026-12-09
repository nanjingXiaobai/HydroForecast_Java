package com.yr.wds.xinyidai.common.cev.flood.shortForecast;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.nari.slsd.hps.dbmgr.conf.DBConfiguration;
import com.nari.slsd.hps.dbmgr.conf.ServiceJDBC;
import com.nari.slsd.hps.dbmgr.conf.SqlManager;
import com.nari.slsd.hps.dbmgr.dao.ClassConvertTool;
import com.nari.slsd.hydro.backend.unified.constant.EnumConstant;
import com.nari.slsd.hydro.backend.unified.dobj.ADXLD;
import com.nari.slsd.hydro.backend.unified.dobj.HFIdx;
import com.yr.wds.xinyidai.common.cev.flood.util.DateFormatter;
import com.yr.wds.xinyidai.common.cev.flood.util.Message;
import com.yr.wds.xinyidai.common.cev.flood.util.TimeUtil;
import org.apache.commons.lang.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 乌江项目现场定制的站点预报过程查看接口。
 *
 * <p>只读 HFIDX / ADXLD，不复用或改动原结果管理保存、删除等业务方法。</p>
 */
public class WujiangStationProcessResult {

    private static final Logger LOGGER = LoggerFactory.getLogger(WujiangStationProcessResult.class);
    private static final String CONFIG_PATH = System.getProperty("user.dir") + "/conf/forecast/stationForecastProcess.json";
    private static final String LONG_TERM_CONFIG_PATH = System.getProperty("user.dir") + "/conf/forecast/stationForecastProcessLongTerm.json";
    private static final String ALL_MODEL = "全部模型方案";
    private static final String ALL_FORECASTER = "全部";
    private static final int DEFAULT_MAX_PLAN_COUNT = 200;
    private static final int DEFAULT_CHART_MAX_LINES = 6;
    private static final int ADXLD_QUERY_BATCH_SIZE = 40;
    private static final int SQL_LOG_PARAMETER_LIMIT = 20;
    private static final String SHORT_TERM = "shortTerm";
    private static final String LONG_TERM_MONTH = "longTermMonth";
    private static final String LONG_TERM_XUN = "longTermXun";
    private static final String LONG_TERM_DAY = "longTermDay";
    private static final String HFIDX_FIELDS = "ADID,YBT,YBDT,YBNUM,TIMETYPE,TIMESPAN,BFP,BADJ,HFFL,FXT,HL_1,HL_3,HL_5,HL_7,S1,S2,BREC,FPAREA,YBR,BPUB,SCHNAME,FOREOBJNAME,SECNAME,MODELNAME,RESTYPE,FORECASTTYPE";

    private WujiangStationProcessResult() {
    }

    /** 主配置不存在时，整个站点预报过程功能不启用。 */
    public static boolean isEnabled() {
        return isEnabled(CONFIG_PATH);
    }

    static boolean isEnabled(String configPath) {
        return StringUtils.isNotBlank(configPath) && new File(configPath).isFile();
    }

    public static Message config(JSONObject params) {
        if (!isEnabled()) return disabledMessage();
        JSONObject config = loadConfig();
        JSONObject longTermConfig = loadLongTermConfig();
        boolean longTermEnabled = isLongTermEnabled(config, longTermConfig);
        JSONObject data = new JSONObject(true);
        data.put("page", config.getJSONObject("page"));
        data.put("resultTypes", availableResultTypes(longTermConfig, longTermEnabled));
        data.put("longTermEnabled", longTermEnabled);
        data.put("timeTypes", config.getJSONArray("timeTypes"));
        data.put("groups", config.getJSONArray("groups"));
        data.put("elementMap", config.getJSONObject("elementMap"));
        return new Message().ok(666, "success").addData("data", data);
    }

    public static Message tree(JSONObject params) {
        if (!isEnabled()) return disabledMessage();
        String resultType = resolveResultType(params);
        JSONObject shortTermConfig = loadConfig();
        JSONObject longTermConfig = loadLongTermConfig();
        if (isLongTerm(resultType) && !isLongTermEnabled(shortTermConfig, longTermConfig)) {
            JSONObject data = new JSONObject(true);
            data.put("tree", new JSONArray());
            data.put("longTermEnabled", false);
            return new Message().ok(666, "success").addData("data", data);
        }
        JSONObject config = isLongTerm(resultType) ? longTermConfig : shortTermConfig;
        JSONArray configuredSequences = config.getJSONArray("sequences");
        boolean includeDisabled = params != null && params.getBooleanValue("includeDisabled");
        boolean onlyHasData = params == null || !params.containsKey("onlyHasData") || params.getBooleanValue("onlyHasData");
        JSONObject pageConfig = shortTermConfig.getJSONObject("page");
        boolean filterTreeByData = pageConfig == null
                || !pageConfig.containsKey("filterTreeByData")
                || pageConfig.getBooleanValue("filterTreeByData");
        String keyword = params == null ? "" : StringUtils.trimToEmpty(params.getString("keyword"));

        List<JSONObject> sequences;
        if (configuredSequences != null && !configuredSequences.isEmpty()) {
            sequences = configuredSequences.stream()
                    .map(item -> normalizeSequence((JSONObject) item, config, resultType))
                    .filter(item -> item != null)
                    .filter(item -> includeDisabled || item.getBooleanValue("enabled"))
                    .filter(item -> StringUtils.isBlank(keyword) || matchKeyword(item, keyword))
                    .collect(Collectors.toList());
            if (onlyHasData && filterTreeByData) {
                List<JSONObject> hasDataSequences = filterSequencesWithPlan(sequences);
                if (!hasDataSequences.isEmpty()) {
                    sequences = hasDataSequences;
                }
            }
        } else {
            sequences = querySequenceFromHfidx(keyword, config);
        }

        JSONObject data = new JSONObject(true);
        data.put("tree", groupSequences(sequences, config.getJSONArray("groups")));
        return new Message().ok(666, "success").addData("data", data);
    }

    public static Message options(JSONObject params) {
        if (!isEnabled()) return disabledMessage();
        List<HFIdx> plans = queryPlans(params, false);

        Set<String> modelSet = new LinkedHashSet<>();
        Set<String> forecasterSet = new LinkedHashSet<>();
        for (HFIdx plan : plans) {
            String modelName = firstNotBlank(plan.getSchname(), plan.getModelName());
            if (StringUtils.isNotBlank(modelName)) {
                modelSet.add(modelName);
            }
            if (StringUtils.isNotBlank(plan.getYbr())) {
                forecasterSet.add(plan.getYbr());
            }
        }

        JSONArray modelSchemes = new JSONArray();
        modelSchemes.add(option(ALL_MODEL, ALL_MODEL));
        modelSet.stream().sorted().forEach(item -> modelSchemes.add(option(item, item)));

        JSONArray forecasters = new JSONArray();
        forecasters.add(option(ALL_FORECASTER, ALL_FORECASTER));
        forecasterSet.stream().sorted().forEach(item -> forecasters.add(option(item, item)));

        JSONObject data = new JSONObject(true);
        data.put("modelSchemes", modelSchemes);
        data.put("forecasters", forecasters);
        data.put("modelNames", names(modelSchemes));
        data.put("forecasterNames", names(forecasters));
        return new Message().ok(666, "success").addData("data", data);
    }

    public static Message query(JSONObject params) {
        if (!isEnabled()) return disabledMessage();
        LOGGER.info("[flood_stationProcess_query] requestParams={}", JSON.toJSONString(params));
        JSONObject config = loadConfig();
        JSONObject page = config.getJSONObject("page");
        int maxPlanCount = intValue(page, "maxPlanCount", DEFAULT_MAX_PLAN_COUNT);
        int chartMaxLines = intValue(page, "chartMaxLines", DEFAULT_CHART_MAX_LINES);
        int digit = resolveDigit(params, config);
        String unit = resolveUnit(params, config);
        String resultType = resolveResultType(params);

        List<HFIdx> plans = queryPlans(params, true);
        boolean hasMore = plans.size() > maxPlanCount;
        if (hasMore) {
            plans = new ArrayList<>(plans.subList(0, maxPlanCount));
        }

        List<ADXLD> values = queryAdxld(plans);
        Map<String, List<ADXLD>> valueMap = values.stream().collect(Collectors.groupingBy(WujiangStationProcessResult::adxldKey));
        List<String> unmatchedPlanKeys = plans.stream()
                .map(WujiangStationProcessResult::planKey)
                .filter(key -> !valueMap.containsKey(key))
                .collect(Collectors.toList());
        LOGGER.info("[flood_stationProcess_query] hfidxCount={}, adxldCount={}, matchedPlanCount={}, unmatchedPlanCount={}, unmatchedPlanKeys={}",
                plans.size(), values.size(), plans.size() - unmatchedPlanKeys.size(), unmatchedPlanKeys.size(), unmatchedPlanKeys);

        int maxStep = 0;
        List<JSONObject> tableData = new ArrayList<>();
        for (HFIdx plan : plans) {
            List<ADXLD> process = valueMap.getOrDefault(planKey(plan), Collections.emptyList());
            if (process.isEmpty()) {
                continue;
            }
            process = process.stream().sorted(Comparator.comparing(ADXLD::getDt, Comparator.nullsLast(Comparator.naturalOrder()))).collect(Collectors.toList());
            JSONObject row = buildRow(plan, process, digit, resultType);
            maxStep = Math.max(maxStep, row.getIntValue("maxStep"));
            tableData.add(row);
        }

        JSONArray forecastSteps = new JSONArray();
        for (int i = 0; i <= maxStep; i++) {
            forecastSteps.add(i);
        }

        JSONObject data = new JSONObject(true);
        data.put("forecastSteps", forecastSteps);
        data.put("tableHeader", buildTableHeader(maxStep, resultType));
        data.put("tableData", tableData);
        data.put("chartRows", tableData.stream().limit(chartMaxLines).collect(Collectors.toList()));

        JSONObject summary = new JSONObject(true);
        summary.put("planCount", tableData.size());
        summary.put("maxStep", maxStep);
        summary.put("unit", unit);
        summary.put("digit", digit);
        summary.put("hasMore", hasMore);
        summary.put("resultType", resultType);
        summary.put("timeGranularity", timeGranularity(resultType));
        summary.put("timeFormat", timeFormat(resultType));
        data.put("summary", summary);
        LOGGER.info("[flood_stationProcess_query] responsePlanCount={}, maxStep={}, hasMore={}", tableData.size(), maxStep, hasMore);
        return new Message().ok(666, "success").addData("data", data);
    }

    private static JSONObject buildRow(HFIdx plan, List<ADXLD> process, int digit, String resultType) {
        JSONObject row = new JSONObject(true);
        String ybdtFull = formatFull(plan.getYbdt());
        String ybtFull = formatFull(plan.getYbt());
        row.put("planId", firstNotBlank(plan.getAdid(), "") + "-" + ybdtFull.replaceAll("[^0-9]", ""));
        row.put("adid", plan.getAdid());
        row.put("forecastTime", formatDisplayTime(plan.getYbdt(), resultType));
        row.put("forecastTimeFull", ybdtFull);
        row.put("basisTime", formatDisplayTime(plan.getYbt(), resultType));
        row.put("basisTimeFull", ybtFull);
        row.put("modelName", firstNotBlank(plan.getSchname(), plan.getModelName()));
        row.put("forecaster", StringUtils.defaultIfBlank(plan.getYbr(), "--"));
        row.put("timeStep", displayTimeStep(plan.getTimespan(), resultType));

        JSONObject actualTimes = new JSONObject(true);
        int maxStep = 0;
        for (int i = 0; i < process.size(); i++) {
            ADXLD item = process.get(i);
            int step = calcDisplayStep(plan, item, i, resultType);
            if (step < 0) {
                step = i;
            }
            maxStep = Math.max(maxStep, step);
            String prop = "v" + step;
            row.put(prop, round(item.getD(), digit));
            actualTimes.put(prop, formatDisplayTime(item.getDt(), resultType));
        }
        row.put("actualTimes", actualTimes);
        row.put("maxStep", maxStep);
        return row;
    }

    private static int calcStep(HFIdx plan, ADXLD item, int index) {
        Calendar start = item.getT() != null ? item.getT() : plan.getYbt();
        Calendar dt = item.getDt();
        int timeSpan = plan.getTimespan() > 0 ? plan.getTimespan() : 1;
        if (start == null || dt == null) {
            return index;
        }
        long diffMillis = dt.getTimeInMillis() - start.getTimeInMillis();
        double diffHours = diffMillis / 3600000.0;
        return (int) Math.round(diffHours / timeSpan);
    }

    private static int calcMonthStep(HFIdx plan, ADXLD item, int index) {
        Calendar start = item.getT() != null ? item.getT() : plan.getYbt();
        Calendar dt = item.getDt();
        int timeSpan = plan.getTimespan() > 0 ? plan.getTimespan() : 1;
        if (start == null || dt == null) {
            return index;
        }
        int months = (dt.get(Calendar.YEAR) - start.get(Calendar.YEAR)) * 12
                + dt.get(Calendar.MONTH) - start.get(Calendar.MONTH);
        return Math.round((float) months / timeSpan);
    }

    private static int calcDisplayStep(HFIdx plan, ADXLD item, int index, String resultType) {
        if (LONG_TERM_MONTH.equals(resultType)) {
            return calcMonthStep(plan, item, index);
        }
        Calendar start = item.getT() != null ? item.getT() : plan.getYbt();
        Calendar dt = item.getDt();
        int timeSpan = plan.getTimespan() > 0 ? plan.getTimespan() : 1;
        if (start == null || dt == null) {
            return index;
        }
        if (LONG_TERM_XUN.equals(resultType)) {
            int startXun = start.get(Calendar.YEAR) * 36 + start.get(Calendar.MONTH) * 3 + xunIndex(start);
            int endXun = dt.get(Calendar.YEAR) * 36 + dt.get(Calendar.MONTH) * 3 + xunIndex(dt);
            return Math.round((float) (endXun - startXun) / timeSpan);
        }
        if (LONG_TERM_DAY.equals(resultType)) {
            long diffMillis = dayStart(dt).getTimeInMillis() - dayStart(start).getTimeInMillis();
            return Math.round((float) (diffMillis / 86400000L) / timeSpan);
        }
        return calcStep(plan, item, index);
    }

    private static List<HFIdx> queryPlans(JSONObject params, boolean includeOptionsFilter) {
        String resultType = resolveResultType(params);
        if (isLongTerm(resultType) && !isLongTermEnabled(loadConfig(), loadLongTermConfig())) {
            LOGGER.info("[flood_stationProcess_query] long-term result is disabled for current project, resultType={}", resultType);
            return Collections.emptyList();
        }
        List<Object> args = new ArrayList<>();
        StringBuilder sql = new StringBuilder("select ").append(HFIDX_FIELDS).append(" from HFIDX where 1=1 ");

        String sequenceCode = value(params, "sequenceCode");
        String explicitAdid = StringUtils.isNumeric(sequenceCode) ? sequenceCode : "";
        if (StringUtils.isNotBlank(explicitAdid)) {
            sql.append(" and ADID = ? ");
            args.add(explicitAdid);
        } else {
            String foreObjName = firstNotBlank(value(params, "foreObjName"), value(params, "stationName"));
            String secName = firstNotBlank(value(params, "secName"), value(params, "stationName"));
            if (StringUtils.isNotBlank(foreObjName) && StringUtils.isNotBlank(secName) && StringUtils.equals(foreObjName, secName)) {
                sql.append(" and (FOREOBJNAME = ? or SECNAME = ?) ");
                args.add(foreObjName);
                args.add(secName);
            } else {
                if (StringUtils.isNotBlank(foreObjName)) {
                    sql.append(" and FOREOBJNAME = ? ");
                    args.add(foreObjName);
                }
                if (StringUtils.isNotBlank(secName)) {
                    sql.append(" and SECNAME = ? ");
                    args.add(secName);
                }
            }
        }

        boolean monthly = LONG_TERM_MONTH.equals(resultType);
        boolean dateOnly = LONG_TERM_XUN.equals(resultType) || LONG_TERM_DAY.equals(resultType);
        Calendar beginTime = monthly ? parseMonthBoundary(value(params, "beginTime"), false)
                : dateOnly ? parseDateBoundary(value(params, "beginTime"), false) : parseCalendar(value(params, "beginTime"));
        Calendar endTime = monthly ? parseMonthBoundary(value(params, "endTime"), true)
                : dateOnly ? parseDateBoundary(value(params, "endTime"), true) : parseCalendar(value(params, "endTime"));
        String timeField = "basisTime".equalsIgnoreCase(value(params, "timeType")) ? "YBT" : "YBDT";
        if (beginTime != null) {
            sql.append(" and ").append(timeField).append(" >= ? ");
            args.add(beginTime);
        }
        if (endTime != null) {
            sql.append(" and ").append(timeField).append(monthly || dateOnly ? " < ? " : " <= ? ");
            args.add(endTime);
        }

        if (includeOptionsFilter) {
            String forecaster = value(params, "forecaster");
            if (StringUtils.isNotBlank(forecaster) && !ALL_FORECASTER.equals(forecaster)) {
                sql.append(" and YBR = ? ");
                args.add(forecaster);
            }
            String modelName = value(params, "modelName");
            if (StringUtils.isNotBlank(modelName) && !ALL_MODEL.equals(modelName)) {
                sql.append(" and (SCHNAME = ? or MODELNAME = ?) ");
                args.add(modelName);
                args.add(modelName);
            }
        }

        sql.append(" order by YBT asc, YBDT asc, SCHNAME asc ");
        logSql("HFIDX", sql.toString(), args);
        try {
            List<HFIdx> rawPlans = executeSqlWithRetry("HFIDX", sql.toString(), HFIdx.class, args);
            List<HFIdx> plans = rawPlans.stream()
                    .filter(item -> StringUtils.isNotBlank(explicitAdid) || matchRestType(item, params))
                    .filter(item -> StringUtils.isNotBlank(explicitAdid) || matchForecastType(item, params))
                    .collect(Collectors.toList());
            LOGGER.info("[flood_stationProcess_query][HFIDX] rawCount={}, filteredCount={}, explicitAdid={}",
                    rawPlans.size(), plans.size(), StringUtils.defaultIfBlank(explicitAdid, "--"));
            return plans;
        } catch (Exception e) {
            LOGGER.error("[flood_stationProcess_query][HFIDX] query failed", e);
            return Collections.emptyList();
        }
    }

    private static List<ADXLD> queryAdxld(List<HFIdx> plans) {
        if (plans.isEmpty()) {
            return Collections.emptyList();
        }

        Map<String, HFIdx> uniquePlans = new LinkedHashMap<>();
        for (HFIdx plan : plans) {
            uniquePlans.putIfAbsent(planKey(plan), plan);
        }

        long start = System.currentTimeMillis();
        try {
            List<HFIdx> uniquePlanList = new ArrayList<>(uniquePlans.values());
            List<ADXLD> result = new ArrayList<>();
            int batchCount = (uniquePlanList.size() + ADXLD_QUERY_BATCH_SIZE - 1) / ADXLD_QUERY_BATCH_SIZE;
            for (int fromIndex = 0; fromIndex < uniquePlanList.size(); fromIndex += ADXLD_QUERY_BATCH_SIZE) {
                int toIndex = Math.min(fromIndex + ADXLD_QUERY_BATCH_SIZE, uniquePlanList.size());
                List<HFIdx> batchPlans = uniquePlanList.subList(fromIndex, toIndex);
                StringBuilder sql = new StringBuilder("SELECT ADID,T,DT,D,S,FP,YBDT FROM ADXLD WHERE ");
                List<Object> args = new ArrayList<>();
                for (int index = 0; index < batchPlans.size(); index++) {
                    HFIdx plan = batchPlans.get(index);
                    if (index > 0) {
                        sql.append(" OR ");
                    }
                    sql.append("(ADID = ?");
                    args.add(plan.getAdid());
                    if (plan.getYbt() != null) {
                        sql.append(" AND T = ?");
                        args.add(plan.getYbt());
                    }
                    if (plan.getYbdt() != null) {
                        sql.append(" AND YBDT = ?");
                        args.add(plan.getYbdt());
                    }
                    sql.append(")");
                }
                sql.append(" ORDER BY ADID ASC,T ASC,YBDT ASC,DT ASC");
                int batchNumber = fromIndex / ADXLD_QUERY_BATCH_SIZE + 1;
                String stage = "ADXLD_" + batchNumber + "_OF_" + batchCount;
                logSql(stage, sql.toString(), args);
                result.addAll(executeSqlWithRetry(stage, sql.toString(), ADXLD.class, args));
            }
            LOGGER.info("[flood_stationProcess_query][ADXLD] requestedPlanCount={}, uniquePlanCount={}, batchCount={}, resultCount={}, elapsedMs={}",
                    plans.size(), uniquePlans.size(), batchCount, result.size(), System.currentTimeMillis() - start);
            return result;
        } catch (Exception e) {
            LOGGER.error("[flood_stationProcess_query][ADXLD] batch query failed", e);
            return Collections.emptyList();
        }
    }

    private static void logSql(String stage, String sql, List<Object> args) {
        String flag = "TREE_HFIDX".equals(stage) ? "flood_stationProcess_tree" : "flood_stationProcess_query";
        LOGGER.info("[{}][{}] parameterizedSql={}", flag, stage, sql);
        if (args.size() <= SQL_LOG_PARAMETER_LIMIT) {
            LOGGER.info("[{}][{}] parameters={}", flag, stage, args);
            LOGGER.info("[{}][{}] executableSql={}", flag, stage, renderSql(sql, args));
        } else {
            LOGGER.info("[{}][{}] parameterCount={}, executableSql omitted", flag, stage, args.size());
        }
    }

    private static <T> List<T> executeSqlWithRetry(String stage, String sql, Class<T> resultType, List<Object> args) throws Exception {
        try {
            return executeSqlDirect(sql, resultType, args);
        } catch (SQLException firstException) {
            LOGGER.warn("[{}] database read failed on first attempt, retry once, reason={}", stage, firstException.getMessage());
            return executeSqlDirect(sql, resultType, args);
        }
    }

    private static <T> List<T> executeSqlDirect(String sql, Class<T> resultType, List<Object> args) throws Exception {
        String serviceMark = DBConfiguration.getInstance().getServiceMark();
        ServiceJDBC service = SqlManager.getSqlUserByService(serviceMark);
        if (service == null) {
            throw new SQLException("Database service is not configured: " + serviceMark);
        }

        Class.forName(service.getDriver());
        try (Connection connection = DriverManager.getConnection(service.getUrl(), service.getUser(), service.getPassword());
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setFetchSize(50);
            for (int i = 0; i < args.size(); i++) {
                setStatementParameter(statement, i + 1, args.get(i));
            }
            try (ResultSet resultSet = statement.executeQuery()) {
                List<T> result = ClassConvertTool.getObject(resultType.getName(), resultSet);
                return result == null ? Collections.emptyList() : result;
            }
        }
    }

    private static void setStatementParameter(PreparedStatement statement, int index, Object value) throws SQLException {
        if (value instanceof Calendar) {
            statement.setTimestamp(index, new Timestamp(((Calendar) value).getTimeInMillis()));
        } else if (value instanceof java.util.Date) {
            statement.setTimestamp(index, new Timestamp(((java.util.Date) value).getTime()));
        } else {
            statement.setObject(index, value);
        }
    }

    private static String renderSql(String sql, List<Object> args) {
        StringBuilder result = new StringBuilder();
        int argIndex = 0;
        for (int i = 0; i < sql.length(); i++) {
            char ch = sql.charAt(i);
            if (ch == '?' && argIndex < args.size()) {
                result.append(sqlLiteral(args.get(argIndex++)));
            } else {
                result.append(ch);
            }
        }
        return result.toString();
    }

    private static String sqlLiteral(Object value) {
        if (value == null) {
            return "NULL";
        }
        if (value instanceof Calendar) {
            return "TO_DATE('" + formatFull((Calendar) value) + "','YYYY-MM-DD HH24:MI:SS')";
        }
        if (value instanceof Number) {
            return value.toString();
        }
        return "'" + value.toString().replace("'", "''") + "'";
    }

    private static List<JSONObject> querySequenceFromHfidx(String keyword, JSONObject config) {
        String sql = "select " + HFIDX_FIELDS + " from HFIDX order by FOREOBJNAME asc, SECNAME asc, RESTYPE asc, FORECASTTYPE asc";
        List<HFIdx> list;
        try {
            list = executeSqlWithRetry("SEQUENCE_HFIDX", sql, HFIdx.class, Collections.emptyList());
        } catch (Exception e) {
            LOGGER.error("[flood_stationProcess_tree] fallback HFIDX query failed", e);
            return Collections.emptyList();
        }
        Map<String, JSONObject> map = new LinkedHashMap<>();
        for (HFIdx item : list) {
            JSONObject seq = fromHfIdx(item, config);
            if (StringUtils.isNotBlank(keyword) && !matchKeyword(seq, keyword)) {
                continue;
            }
            map.putIfAbsent(seq.getString("id"), seq);
        }
        return new ArrayList<>(map.values());
    }

    private static JSONObject fromHfIdx(HFIdx item, JSONObject config) {
        JSONObject seq = new JSONObject(true);
        String restLabel = toResTypeLabel(item.getResType());
        String forecastLabel = toForecastTypeLabel(item.getForecastType());
        String stationName = firstNotBlank(item.getSecName(), item.getForeObjName());
        String elementLabel = normalizeElementLabel(restLabel);
        JSONObject element = elementInfo(elementLabel, config);

        String sequenceCode = stationName + "-" + item.getResType() + "-" + item.getForecastType();
        seq.put("id", sequenceCode);
        seq.put("label", stationName + element.getString("label"));
        seq.put("sequenceCode", sequenceCode);
        seq.put("code", sequenceCode);
        seq.put("stationName", stationName);
        seq.put("stationType", stationType(forecastLabel));
        seq.put("foreObjName", item.getForeObjName());
        seq.put("secName", item.getSecName());
        seq.put("restType", restLabel);
        seq.put("restTypeCode", item.getResType());
        seq.put("forecastType", forecastLabel);
        seq.put("forecastTypeCode", item.getForecastType());
        seq.putAll(element);
        seq.put("enabled", true);
        return seq;
    }

    private static JSONArray groupSequences(List<JSONObject> sequences, JSONArray groups) {
        JSONArray tree = new JSONArray();
        Set<String> used = new LinkedHashSet<>();
        if (groups != null) {
            for (int i = 0; i < groups.size(); i++) {
                JSONObject group = groups.getJSONObject(i);
                JSONArray stationTypes = group.getJSONArray("stationTypes");
                JSONArray children = new JSONArray();
                for (JSONObject seq : sequences) {
                    boolean matchedByGroupId = StringUtils.equals(group.getString("id"), seq.getString("groupId"));
                    boolean matchedByStationType = StringUtils.isBlank(seq.getString("groupId"))
                            && (stationTypes == null || stationTypes.contains(seq.getString("stationType")));
                    if (matchedByGroupId || matchedByStationType) {
                        children.add(seq);
                        used.add(seq.getString("id"));
                    }
                }
                JSONObject node = new JSONObject(true);
                node.put("id", group.getString("id"));
                node.put("label", group.getString("label"));
                node.put("children", children);
                tree.add(node);
            }
        }
        JSONArray otherChildren = new JSONArray();
        for (JSONObject seq : sequences) {
            if (!used.contains(seq.getString("id"))) {
                otherChildren.add(seq);
            }
        }
        if (!otherChildren.isEmpty()) {
            JSONObject other = new JSONObject(true);
            other.put("id", "other-group");
            other.put("label", "其他预报序列");
            other.put("children", otherChildren);
            tree.add(other);
        }
        return tree;
    }

    private static JSONObject normalizeSequence(JSONObject item, JSONObject config, String resultType) {
        JSONObject seq = new JSONObject(true);
        seq.putAll(item);
        if (isLongTerm(resultType)) {
            if (!resultType.equals(item.getString("resultType"))) {
                return null;
            }
        }
        seq.put("code", firstNotBlank(item.getString("code"), item.getString("sequenceCode"), item.getString("id")));
        seq.put("sequenceCode", firstNotBlank(item.getString("sequenceCode"), seq.getString("code")));
        seq.put("resultType", resultType);
        String elementLabel = firstNotBlank(item.getString("elementLabel"), item.getString("restType"), inferElementLabel(seq.getString("sequenceCode")));
        seq.putAll(elementInfo(elementLabel, config));
        if (!seq.containsKey("enabled")) {
            seq.put("enabled", true);
        }
        return seq;
    }

    private static List<JSONObject> filterSequencesWithPlan(List<JSONObject> sequences) {
        if (sequences.isEmpty()) {
            return Collections.emptyList();
        }

        List<Object> args = new ArrayList<>();
        boolean allHaveAdid = sequences.stream()
                .map(item -> item.getString("sequenceCode"))
                .allMatch(StringUtils::isNumeric);
        String selectFields = allHaveAdid ? "distinct ADID" : HFIDX_FIELDS;
        StringBuilder sql = new StringBuilder("select ").append(selectFields).append(" from HFIDX");
        if (allHaveAdid) {
            sql.append(" where ADID in (");
            for (int i = 0; i < sequences.size(); i++) {
                if (i > 0) {
                    sql.append(",");
                }
                sql.append("?");
                args.add(sequences.get(i).getString("sequenceCode"));
            }
            sql.append(")");
        }
        logSql("TREE_HFIDX", sql.toString(), args);

        long start = System.currentTimeMillis();
        try {
            List<HFIdx> plans = executeSqlWithRetry("TREE_HFIDX", sql.toString(), HFIdx.class, args);
            List<JSONObject> result = sequences.stream()
                    .filter(sequence -> plans.stream().anyMatch(plan -> matchesSequence(plan, sequence)))
                    .collect(Collectors.toList());
            LOGGER.info("[flood_stationProcess_tree] configuredSequenceCount={}, hfidxCount={}, matchedSequenceCount={}, elapsedMs={}",
                    sequences.size(), plans.size(), result.size(), System.currentTimeMillis() - start);
            return result;
        } catch (Exception e) {
            LOGGER.error("[flood_stationProcess_tree] batch HFIDX query failed, keep configured tree", e);
            return Collections.emptyList();
        }
    }

    private static boolean matchesSequence(HFIdx plan, JSONObject sequence) {
        String sequenceCode = sequence.getString("sequenceCode");
        if (StringUtils.isNumeric(sequenceCode)) {
            return StringUtils.equals(sequenceCode, plan.getAdid());
        }

        String foreObjName = firstNotBlank(sequence.getString("foreObjName"), sequence.getString("stationName"));
        String secName = firstNotBlank(sequence.getString("secName"), sequence.getString("stationName"));
        boolean stationMatched;
        if (StringUtils.isNotBlank(foreObjName) && StringUtils.isNotBlank(secName) && StringUtils.equals(foreObjName, secName)) {
            stationMatched = StringUtils.equals(foreObjName, plan.getForeObjName()) || StringUtils.equals(secName, plan.getSecName());
        } else {
            stationMatched = (StringUtils.isBlank(foreObjName) || StringUtils.equals(foreObjName, plan.getForeObjName()))
                    && (StringUtils.isBlank(secName) || StringUtils.equals(secName, plan.getSecName()));
        }
        return stationMatched && matchRestType(plan, sequence) && matchForecastType(plan, sequence);
    }

    private static JSONArray buildTableHeader(int maxStep, String resultType) {
        JSONArray header = new JSONArray();
        JSONObject base = new JSONObject(true);
        base.put("label", "方案信息");
        JSONArray baseChildren = new JSONArray();
        boolean monthly = LONG_TERM_MONTH.equals(resultType);
        baseChildren.add(column(monthly ? "方案月份" : "方案时间", "forecastTime", false, null));
        baseChildren.add(column(monthly ? "依据月份" : "依据时间", "basisTime", false, null));
        baseChildren.add(column("模型方案", "modelName", false, null));
        baseChildren.add(column("预报人员", "forecaster", false, null));
        baseChildren.add(column("步长", "timeStep", false, null));
        base.put("children", baseChildren);
        header.add(base);
        for (int i = 0; i <= maxStep; i++) {
            JSONObject group = new JSONObject(true);
            group.put("label", stepHeader(i, resultType));
            JSONArray children = new JSONArray();
            children.add(column(i == 0 ? "起报值" : "+" + i + stepUnit(resultType), "v" + i, false, "numeric"));
            group.put("children", children);
            header.add(group);
        }
        return header;
    }

    private static JSONObject column(String label, String prop, boolean edit, String type) {
        JSONObject column = new JSONObject(true);
        column.put("label", label);
        column.put("prop", prop);
        column.put("edit", edit);
        if (StringUtils.isNotBlank(type)) {
            column.put("type", type);
        }
        return column;
    }

    private static JSONObject loadConfig() {
        return loadJsonConfig(CONFIG_PATH, defaultConfig());
    }

    private static Message disabledMessage() {
        return new Message().error(404, "站点预报过程功能未启用：缺少配置文件 conf/forecast/stationForecastProcess.json");
    }

    private static JSONObject loadLongTermConfig() {
        return loadJsonConfig(LONG_TERM_CONFIG_PATH, defaultLongTermConfig());
    }

    private static JSONObject loadJsonConfig(String path, JSONObject fallback) {
        try {
            File file = new File(path);
            if (file.exists()) {
                String content = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
                return JSON.parseObject(content);
            }
        } catch (Exception e) {
            LOGGER.error("load station process config failed, path={}", path, e);
        }
        return fallback;
    }

    private static JSONObject defaultConfig() {
        return JSON.parseObject("{\n" +
                "  \"page\": {\"routePath\":\"/stationForecastProcess\",\"menuName\":\"乌江结果管理\",\"theme\":\"light\",\"defaultResultType\":\"shortTerm\",\"defaultTimeType\":\"makeTime\",\"defaultTimeRangeHours\":10,\"maxPlanCount\":200,\"chartMaxLines\":6,\"fixedColumnsLeft\":4,\"enableExport\":true,\"enableEdit\":false},\n" +
                "  \"timeTypes\": [{\"label\":\"预报制作时间\",\"value\":\"makeTime\",\"field\":\"YBDT\"},{\"label\":\"预报依据时间\",\"value\":\"basisTime\",\"field\":\"YBT\"}],\n" +
                "  \"elementMap\": {\"流量\":{\"element\":\"flow\",\"label\":\"流量\",\"unit\":\"m³/s\",\"digit\":1},\"水位\":{\"element\":\"waterLevel\",\"label\":\"水位\",\"unit\":\"m\",\"digit\":2},\"区间流量\":{\"element\":\"flow\",\"label\":\"区间流量\",\"unit\":\"m³/s\",\"digit\":1}},\n" +
                "  \"groups\": [{\"id\":\"reservoir-group\",\"label\":\"水库预报序列\",\"stationTypes\":[\"水库\"]},{\"id\":\"hydro-group\",\"label\":\"水文站预报序列\",\"stationTypes\":[\"水文站\"]},{\"id\":\"section-group\",\"label\":\"断面预报序列\",\"stationTypes\":[\"断面\"]}],\n" +
                "  \"sequences\": []\n" +
                "}");
    }

    private static JSONObject defaultLongTermConfig() {
        return JSON.parseObject("{\"resultTypes\":["
                + "{\"label\":\"短期预报\",\"value\":\"shortTerm\",\"pickerType\":\"datetime\",\"format\":\"yyyy-MM-dd HH:mm\"}],"
                + "\"groups\":[{\"id\":\"wujiang-long-term\",\"label\":\"乌江中长期预报\"}],"
                + "\"elementMap\":{\"流量\":{\"element\":\"flow\",\"label\":\"流量\",\"unit\":\"m³/s\",\"digit\":1}},"
                + "\"sequences\":[]}");
    }

    private static JSONObject elementInfo(String label, JSONObject config) {
        JSONObject elementMap = config.getJSONObject("elementMap");
        JSONObject info = elementMap == null ? null : elementMap.getJSONObject(label);
        if (info == null) {
            info = elementMap == null ? null : elementMap.getJSONObject(normalizeElementLabel(label));
        }
        if (info == null) {
            info = new JSONObject(true);
            info.put("element", label != null && label.contains("水位") ? "waterLevel" : "flow");
            info.put("label", normalizeElementLabel(label));
            info.put("unit", label != null && label.contains("水位") ? "m" : "m³/s");
            info.put("digit", label != null && label.contains("水位") ? 2 : 1);
        }
        JSONObject result = new JSONObject(true);
        result.put("element", info.getString("element"));
        result.put("elementLabel", info.getString("label"));
        result.put("unit", info.getString("unit"));
        result.put("digit", info.getIntValue("digit"));
        return result;
    }

    private static boolean matchRestType(HFIdx item, JSONObject params) {
        String requested = firstNotBlank(value(params, "restType"), value(params, "elementLabel"), inferElementLabel(value(params, "sequenceCode")));
        if (StringUtils.isBlank(requested)) {
            return true;
        }
        if (StringUtils.isNumeric(requested)) {
            return item.getResType() == Integer.parseInt(requested);
        }
        String actual = toResTypeLabel(item.getResType());
        String normalized = normalizeElementLabel(requested);
        return StringUtils.contains(actual, requested) || StringUtils.contains(actual, normalized)
                || StringUtils.contains(normalized, normalizeElementLabel(actual));
    }

    private static boolean matchForecastType(HFIdx item, JSONObject params) {
        String requested = value(params, "forecastType");
        if (StringUtils.isBlank(requested)) {
            return true;
        }
        if (StringUtils.isNumeric(requested)) {
            return item.getForecastType() == Integer.parseInt(requested);
        }
        return StringUtils.contains(toForecastTypeLabel(item.getForecastType()), requested);
    }

    private static JSONObject option(String label, String value) {
        JSONObject item = new JSONObject(true);
        item.put("label", label);
        item.put("value", value);
        return item;
    }

    private static JSONArray names(JSONArray options) {
        JSONArray names = new JSONArray();
        for (int i = 0; i < options.size(); i++) {
            names.add(options.getJSONObject(i).getString("value"));
        }
        return names;
    }

    private static String toResTypeLabel(int value) {
        try {
            String label = EnumConstant.HFForeResType.getForeResTypeDescriptionByValue(value);
            return StringUtils.defaultIfBlank(label, String.valueOf(value));
        } catch (Exception e) {
            return String.valueOf(value);
        }
    }

    private static String toForecastTypeLabel(int value) {
        try {
            EnumConstant.HFForeType type = EnumConstant.HFForeType.getType(value);
            return type == null ? String.valueOf(value) : EnumConstant.HFForeType.getDesp(type);
        } catch (Exception e) {
            return String.valueOf(value);
        }
    }

    private static String normalizeElementLabel(String label) {
        if (StringUtils.isBlank(label)) {
            return "流量";
        }
        if (label.contains("水位") || StringUtils.equalsIgnoreCase(label, "waterLevel")) {
            return "水位";
        }
        if (label.contains("区间")) {
            return "区间流量";
        }
        return "流量";
    }

    private static String inferElementLabel(String sequenceCode) {
        if (StringUtils.isBlank(sequenceCode)) {
            return "";
        }
        String code = sequenceCode.toUpperCase();
        if (code.endsWith("-Z") || code.endsWith("_Z") || code.endsWith("Z")) {
            return "水位";
        }
        if (code.contains("IQ")) {
            return "区间流量";
        }
        if (code.endsWith("-Q") || code.endsWith("_Q") || code.endsWith("Q")) {
            return "流量";
        }
        return "";
    }

    private static String stationType(String forecastLabel) {
        if (StringUtils.contains(forecastLabel, "水库") || StringUtils.contains(forecastLabel, "入库")) {
            return "水库";
        }
        if (StringUtils.contains(forecastLabel, "断面") || StringUtils.contains(forecastLabel, "区间")) {
            return "断面";
        }
        return "水文站";
    }

    private static boolean matchKeyword(JSONObject item, String keyword) {
        String text = (item.getString("label") + " " + item.getString("code") + " " + item.getString("sequenceCode") + " " + item.getString("stationName") + " " + item.getString("elementLabel")).toLowerCase();
        return text.contains(keyword.toLowerCase());
    }

    private static String planKey(HFIdx item) {
        return firstNotBlank(item.getAdid(), "") + "|" + formatFull(item.getYbt()) + "|" + formatFull(item.getYbdt());
    }

    private static String adxldKey(ADXLD item) {
        return firstNotBlank(item.getAdid(), "") + "|" + formatFull(item.getT()) + "|" + formatFull(item.getYbdt());
    }

    private static Calendar parseCalendar(String time) {
        if (StringUtils.isBlank(time)) {
            return null;
        }
        try {
            return DateFormatter.SECOND_FORMATTER.parseCalendar(time);
        } catch (Exception e) {
            return DateFormatter.parseCalendar(() -> time);
        }
    }

    private static Calendar parseMonthBoundary(String time, boolean exclusiveEnd) {
        if (StringUtils.isBlank(time)) {
            return null;
        }
        String value = time.trim();
        if (value.matches("\\d{4}-\\d{1,2}")) {
            String[] parts = value.split("-");
            Calendar calendar = Calendar.getInstance();
            calendar.clear();
            calendar.set(Integer.parseInt(parts[0]), Integer.parseInt(parts[1]) - 1, 1, 0, 0, 0);
            if (exclusiveEnd) {
                calendar.add(Calendar.MONTH, 1);
            }
            return calendar;
        }
        Calendar calendar = parseCalendar(value);
        if (calendar != null) {
            calendar.set(Calendar.DAY_OF_MONTH, 1);
            calendar.set(Calendar.HOUR_OF_DAY, 0);
            calendar.set(Calendar.MINUTE, 0);
            calendar.set(Calendar.SECOND, 0);
            calendar.set(Calendar.MILLISECOND, 0);
            if (exclusiveEnd) {
                calendar.add(Calendar.MONTH, 1);
            }
        }
        return calendar;
    }

    private static Calendar parseDateBoundary(String time, boolean exclusiveEnd) {
        if (StringUtils.isBlank(time)) {
            return null;
        }
        String value = time.trim();
        Calendar calendar = value.matches("\\d{4}-\\d{2}-\\d{2}")
                ? DateFormatter.DATE_FORMATTER.parseCalendar(value)
                : parseCalendar(value);
        if (calendar == null) {
            return null;
        }
        calendar = dayStart(calendar);
        if (exclusiveEnd) {
            calendar.add(Calendar.DAY_OF_MONTH, 1);
        }
        return calendar;
    }

    private static Calendar dayStart(Calendar source) {
        Calendar calendar = (Calendar) source.clone();
        calendar.set(Calendar.HOUR_OF_DAY, 0);
        calendar.set(Calendar.MINUTE, 0);
        calendar.set(Calendar.SECOND, 0);
        calendar.set(Calendar.MILLISECOND, 0);
        return calendar;
    }

    private static int xunIndex(Calendar calendar) {
        int day = calendar.get(Calendar.DAY_OF_MONTH);
        return day <= 10 ? 0 : day <= 20 ? 1 : 2;
    }

    private static Object round(Double value, int digit) {
        if (value == null) {
            return null;
        }
        return BigDecimal.valueOf(value).setScale(digit, RoundingMode.HALF_UP).doubleValue();
    }

    private static String formatFull(Calendar calendar) {
        return TimeUtil.CalendarToString(calendar, DateFormatter.SECOND_FORMATTER);
    }

    private static String formatMinute(Calendar calendar) {
        return TimeUtil.CalendarToString(calendar, DateFormatter.MINUTE_FORMATTER);
    }

    private static String formatMonth(Calendar calendar) {
        if (calendar == null) {
            return "";
        }
        return String.format("%04d-%02d", calendar.get(Calendar.YEAR), calendar.get(Calendar.MONTH) + 1);
    }

    private static String formatDate(Calendar calendar) {
        if (calendar == null) {
            return "";
        }
        return String.format("%04d-%02d-%02d", calendar.get(Calendar.YEAR), calendar.get(Calendar.MONTH) + 1,
                calendar.get(Calendar.DAY_OF_MONTH));
    }

    private static String formatXun(Calendar calendar) {
        if (calendar == null) {
            return "";
        }
        String[] names = {"上旬", "中旬", "下旬"};
        return formatMonth(calendar) + " " + names[xunIndex(calendar)];
    }

    private static String formatDisplayTime(Calendar calendar, String resultType) {
        if (LONG_TERM_MONTH.equals(resultType)) {
            return formatMonth(calendar);
        }
        if (LONG_TERM_XUN.equals(resultType)) {
            return formatXun(calendar);
        }
        if (LONG_TERM_DAY.equals(resultType)) {
            return formatDate(calendar);
        }
        return formatMinute(calendar);
    }

    private static String timeStep(int timeSpan) {
        return (timeSpan > 0 ? timeSpan : 1) + "小时";
    }

    private static String displayTimeStep(int timeSpan, String resultType) {
        if (SHORT_TERM.equals(resultType)) {
            return timeStep(timeSpan);
        }
        return (timeSpan > 0 ? timeSpan : 1) + stepUnit(resultType);
    }

    private static String resolveResultType(JSONObject params) {
        String type = firstNotBlank(value(params, "resultType"), value(params, "forecastPeriodType"));
        if (LONG_TERM_MONTH.equalsIgnoreCase(type) || "month".equalsIgnoreCase(type) || "mediumLongTerm".equalsIgnoreCase(type)) {
            return LONG_TERM_MONTH;
        }
        if (LONG_TERM_XUN.equalsIgnoreCase(type) || "xun".equalsIgnoreCase(type)) {
            return LONG_TERM_XUN;
        }
        if (LONG_TERM_DAY.equalsIgnoreCase(type) || "day".equalsIgnoreCase(type)) {
            return LONG_TERM_DAY;
        }
        return SHORT_TERM;
    }

    private static boolean isLongTerm(String resultType) {
        return !SHORT_TERM.equals(resultType);
    }

    private static JSONArray availableResultTypes(JSONObject longTermConfig, boolean longTermEnabled) {
        JSONArray configured = longTermConfig.getJSONArray("resultTypes");
        JSONArray result = new JSONArray();
        if (configured != null) {
            for (int i = 0; i < configured.size(); i++) {
                JSONObject item = configured.getJSONObject(i);
                if (longTermEnabled || SHORT_TERM.equals(item.getString("value"))) {
                    result.add(item);
                }
            }
        }
        if (result.isEmpty()) {
            JSONObject shortTerm = new JSONObject(true);
            shortTerm.put("label", "短期预报");
            shortTerm.put("value", SHORT_TERM);
            shortTerm.put("pickerType", "datetime");
            shortTerm.put("format", "yyyy-MM-dd HH:mm");
            shortTerm.put("granularity", "hour");
            result.add(shortTerm);
        }
        return result;
    }

    private static boolean isLongTermEnabled(JSONObject shortTermConfig, JSONObject longTermConfig) {
        if (!isEnabled(LONG_TERM_CONFIG_PATH)) {
            return false;
        }
        JSONObject page = shortTermConfig.getJSONObject("page");
        if (page != null && page.containsKey("enableLongTerm")) {
            return page.getBooleanValue("enableLongTerm");
        }
        JSONArray shortSequences = shortTermConfig.getJSONArray("sequences");
        JSONArray longSequences = longTermConfig.getJSONArray("sequences");
        if (shortSequences == null || longSequences == null || shortSequences.isEmpty() || longSequences.isEmpty()) {
            return false;
        }
        Set<String> shortStations = new LinkedHashSet<>();
        for (int i = 0; i < shortSequences.size(); i++) {
            String stationName = shortSequences.getJSONObject(i).getString("stationName");
            if (StringUtils.isNotBlank(stationName)) {
                shortStations.add(stationName);
            }
        }
        for (int i = 0; i < longSequences.size(); i++) {
            if (shortStations.contains(longSequences.getJSONObject(i).getString("stationName"))) {
                return true;
            }
        }
        return false;
    }

    private static String timeGranularity(String resultType) {
        if (LONG_TERM_MONTH.equals(resultType)) {
            return "month";
        }
        if (LONG_TERM_XUN.equals(resultType)) {
            return "xun";
        }
        if (LONG_TERM_DAY.equals(resultType)) {
            return "day";
        }
        return "hour";
    }

    private static String timeFormat(String resultType) {
        return LONG_TERM_MONTH.equals(resultType) ? "yyyy-MM"
                : isLongTerm(resultType) ? "yyyy-MM-dd" : "yyyy-MM-dd HH:mm";
    }

    private static String stepUnit(String resultType) {
        if (LONG_TERM_MONTH.equals(resultType)) {
            return "月";
        }
        if (LONG_TERM_XUN.equals(resultType)) {
            return "旬";
        }
        if (LONG_TERM_DAY.equals(resultType)) {
            return "日";
        }
        return "步";
    }

    private static String stepHeader(int step, String resultType) {
        if (!isLongTerm(resultType)) {
            return "V" + step;
        }
        return step == 0 ? "起报" + stepUnit(resultType) : "+" + step + stepUnit(resultType);
    }

    private static int resolveDigit(JSONObject params, JSONObject config) {
        if (params != null && params.getInteger("digit") != null) {
            return params.getIntValue("digit");
        }
        String label = firstNotBlank(value(params, "elementLabel"), value(params, "restType"), inferElementLabel(value(params, "sequenceCode")));
        return elementInfo(label, config).getIntValue("digit");
    }

    private static String resolveUnit(JSONObject params, JSONObject config) {
        if (StringUtils.isNotBlank(value(params, "unit"))) {
            return value(params, "unit");
        }
        String label = firstNotBlank(value(params, "elementLabel"), value(params, "restType"), inferElementLabel(value(params, "sequenceCode")));
        return elementInfo(label, config).getString("unit");
    }

    private static int intValue(JSONObject obj, String key, int defaultValue) {
        return obj == null || obj.getInteger(key) == null ? defaultValue : obj.getIntValue(key);
    }

    private static String value(JSONObject obj, String key) {
        return obj == null ? "" : StringUtils.trimToEmpty(obj.getString(key));
    }

    private static String firstNotBlank(String... values) {
        if (values == null) {
            return "";
        }
        for (String value : values) {
            if (StringUtils.isNotBlank(value)) {
                return value;
            }
        }
        return "";
    }

    private static <T> List<List<T>> batches(List<T> list, int size) {
        List<List<T>> result = new ArrayList<>();
        for (int i = 0; i < list.size(); i += size) {
            result.add(list.subList(i, Math.min(i + size, list.size())));
        }
        return result;
    }
}
