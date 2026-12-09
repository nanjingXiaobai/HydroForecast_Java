package com.yr.wds.xinyidai.common.cev.flood.longtermpython;

import com.nari.slsd.hps.dbmgr.conf.DBManager;
import com.yr.wds.xinyidai.common.cev.flood.agentdata.AgentAnnualValue;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Isolated adapter for the monthly Informer/Analog model. */
@Service
public class LongTermPythonService {
    private final LongTermPythonConfiguration configuration;

    public LongTermPythonService(LongTermPythonConfiguration configuration) { this.configuration = configuration; }

    public Map<String, Object> options() {
        LongTermPythonConfiguration.Settings settings = configuration.load();
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("enabled", settings != null);
        result.put("timeTypes", Collections.singletonList("month"));
        result.put("horizonMonths", 12);
        List<Map<String, String>> stations = new ArrayList<Map<String, String>>();
        if (settings != null) for (LongTermPythonConfiguration.Station station : settings.stations) {
            Map<String, String> item = new LinkedHashMap<String, String>();
            item.put("id", station.id); item.put("name", station.name);
            try { item.put("latestFeatureMonth", latestFeatureMonth(station)); }
            catch (RuntimeException ex) {
                item.put("latestFeatureMonth", null);
                item.put("dataError", ex.getMessage());
                org.slf4j.LoggerFactory.getLogger(getClass()).warn("中长期站点数据检查失败: " + station.id, ex);
            }
            stations.add(item);
        }
        result.put("stations", stations);
        return result;
    }

    public Map<String, Object> calculate(String stationId, String forecastStart, Integer horizonMonths) {
        LongTermPythonConfiguration.Settings settings = configuration.load();
        if (settings == null) throw new IllegalStateException("本现场未部署Python中长期预报配置");
        if (horizonMonths == null || horizonMonths != 12) throw new IllegalArgumentException("当前模型只支持未来12个月");
        YearMonth start;
        try { start = YearMonth.parse(forecastStart); }
        catch (Exception ex) { throw new IllegalArgumentException("forecastStart格式应为yyyy-MM"); }
        if (start.isAfter(YearMonth.now().plusMonths(1))) throw new IllegalArgumentException("起报月份超出可用历史数据范围");
        LongTermPythonConfiguration.Station station = settings.station(stationId);
        Path work = null;
        try {
            work = Files.createTempDirectory("longtermpython-");
            PreparedHistory prepared = prepareInput(station, start);
            List<String> history = prepared.rows;
            Path output = work.resolve("output");
            Files.createDirectories(output);
            Map<String, Object> payload = new LinkedHashMap<String, Object>();
            payload.put("stationId", station.id);
            payload.put("forecastStart", start.toString());
            payload.put("featureCsv", String.join("\n", history) + "\n");
            payload.put("estimatedOceanMonths", prepared.estimatedOceanMonths);
            SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
            factory.setConnectTimeout(5000);
            factory.setReadTimeout(360000);
            RestTemplate client = new RestTemplate(factory);
            String endpoint = settings.pythonServiceUrl.replaceAll("/+$", "") + "/predict";
            ResponseEntity<Map> response = client.postForEntity(endpoint, payload, Map.class);
            Map body = response.getBody();
            if (body == null || !(body.get("forecastCsv") instanceof String))
                throw new IllegalStateException("Python服务未返回forecastCsv");
            Files.write(output.resolve("forecast_prediction.csv"),
                    ((String) body.get("forecastCsv")).getBytes(StandardCharsets.UTF_8));
            if (body.get("similarCsv") instanceof String)
                Files.write(output.resolve("similar_years.csv"),
                        ((String) body.get("similarCsv")).getBytes(StandardCharsets.UTF_8));
            for (String key : new String[]{"similarHistoryCsv", "similarFutureCsv"}) {
                if (body.get(key) instanceof String)
                    Files.write(output.resolve(key + ".csv"), ((String) body.get(key)).getBytes(StandardCharsets.UTF_8));
            }
            Path resultCsv = output.resolve("forecast_prediction.csv");
            if (!Files.isRegularFile(resultCsv)) throw new IllegalStateException("模型未生成forecast_prediction.csv");
            List<String> modelHistory = body.get("inputCsv") instanceof String
                    ? Arrays.asList(((String) body.get("inputCsv")).trim().split("\\r?\\n")) : history;
            Map<String, Object> calculated = result(station, start, modelHistory, resultCsv, output.resolve("similar_years.csv"), body.get("modelResult") instanceof Map);
            if (body.get("modelResult") instanceof Map) {
                Map model = (Map) body.get("modelResult");
                calculated.put("modelType", model.get("model_type"));
                calculated.put("modelMethod", model.get("method"));
                calculated.put("dataQuality", model.get("data_quality"));
                calculated.put("analogProcesses", model.get("analog_processes"));
                calculated.put("modelEvaluation", model.get("evaluation"));
                calculated.put("modelResult", model);
                Map importance = (Map) model.get("climate_factor_importance");
                List<Map<String, Object>> ranking = new ArrayList<>();
                for (Object value : (List<?>) importance.get("factors")) {
                    Map factor = (Map) value;
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("code", factor.get("code")); item.put("name", factor.get("name_zh"));
                    item.put("combinedScore", factor.get("importance_index"));
                    item.put("isModelInput", factor.get("is_model_input"));
                    item.put("rank", factor.get("importance_rank")); ranking.add(item);
                }
                ranking.sort((a,b) -> Double.compare(((Number)b.get("combinedScore")).doubleValue(), ((Number)a.get("combinedScore")).doubleValue()));
                calculated.put("factorRanking", ranking);
                calculated.put("factorRankingLabel", "气候因子综合关联指数（合计100）");
                for (Object detail : (List<?>) calculated.get("factorDetails")) {
                    Map item = (Map) detail;
                    for (Map<String,Object> factor : ranking)
                        if (factor.get("code").equals(item.get("code"))) item.put("name",factor.get("name"));
                }
            }
            calculated.put("modelVersion", body.get("modelVersion") instanceof String ? body.get("modelVersion") : "unknown");
            @SuppressWarnings("unchecked")
            List<String> warnings = (List<String>) calculated.get("warnings");
            warnings.addAll(0, prepared.warnings);
            if (body.get("warnings") instanceof List)
                for (Object warning : (List<?>) body.get("warnings"))
                    if (warning instanceof String) warnings.add((String) warning);
            return calculated;
        } catch (IOException ex) {
            throw new IllegalStateException("模型文件处理失败: " + ex.getMessage(), ex);
        } finally {
            if (work != null) deleteWork(work);
        }
    }

    PreparedHistory prepareInput(LongTermPythonConfiguration.Station station, YearMonth start) {
        Map<YearMonth, Double> inflows = readInflows(station, true);
        // Keep the entire requested history, including months with missing source values.
        inflows.keySet().removeIf(month -> !month.isBefore(start));
        Map<String, Map<YearMonth, Double>> samples = readSampleHistory(station);
        YearMonth first = historyFirst(station, inflows, samples, start);
        if (!first.isBefore(start)) throw new IllegalStateException("历史开始月份必须早于起报月份");
        Map<String, Map<YearMonth, Double>> series = readFactorSeries(station, first, start);
        series.put("inflow", inflows);
        List<String> warnings = new ArrayList<>();
        List<String> estimatedOceanMonths = new ArrayList<>();
        if (station.featureCols.size() > 1)
            for (YearMonth month = first; month.isBefore(start); month = month.plusMonths(1))
                for (String column : station.featureCols.subList(1, station.featureCols.size())) {
                    Double value = series.get(column).get(month);
                    if (value == null || !Double.isFinite(value)) { estimatedOceanMonths.add(month.toString()); break; }
                }
        for (String column : station.featureCols)
            ModelHistorySamples.supplement(station.name + "/" + column, series.get(column),
                    samples.get(column), first, start, warnings);
        Map<String, Map<YearMonth, Double>> completed = new LinkedHashMap<>();
        for (String column : station.featureCols)
            completed.put(column, MonthlyLinearFill.fill(station.name + "/" + column,
                    series.get(column), first, start, warnings));
        List<String> output = new ArrayList<>();
        output.add("time," + String.join(",", station.featureCols));
        for (YearMonth month = first; month.isBefore(start); month = month.plusMonths(1)) {
            StringBuilder row = new StringBuilder(month.atDay(1).toString());
            for (String column : station.featureCols) row.append(',').append(completed.get(column).get(month));
            output.add(row.toString());
        }
        validateTrainingHistory(station, output);
        if (station.featureCols.size() > 1 && output.size() - 1 < 48)
            throw new IllegalStateException("起报前历史时间范围不足48个月，无法提供模型所需的3个相似年候选；当前仅"
                    + (output.size() - 1) + "个月");
        warnings.add(0, "本次使用" + first + "至" + start.minusMonths(1) + "的完整月序列；补值仅用于本次计算，不回写数据库");
        for (String warning : warnings)
            org.slf4j.LoggerFactory.getLogger(getClass()).info("中长期输入处理: {}", warning);
        PreparedHistory prepared = new PreparedHistory(output, warnings);
        prepared.estimatedOceanMonths.addAll(estimatedOceanMonths);
        return prepared;
    }

    Map<String, Map<YearMonth, Double>> readSampleHistory(LongTermPythonConfiguration.Station station) {
        return ModelHistorySamples.load(station.id);
    }

    private YearMonth historyFirst(LongTermPythonConfiguration.Station station, Map<YearMonth, Double> inflows,
            Map<String, Map<YearMonth, Double>> samples, YearMonth endExclusive) {
        if (!station.historyStart.isEmpty()) return YearMonth.parse(station.historyStart);
        YearMonth first = null;
        List<YearMonth> months = new ArrayList<>(inflows.keySet());
        if (samples.containsKey("inflow")) months.addAll(samples.get("inflow").keySet());
        for (YearMonth month : months)
            if (month.isBefore(endExclusive) && (first == null || month.isBefore(first))) first = month;
        if (first == null) throw new IllegalStateException(station.name + "起报前数据库及本站历史样本都没有流量记录");
        return first;
    }

    private Map<String, Map<YearMonth, Double>> readFactorSeries(
            LongTermPythonConfiguration.Station station, YearMonth first, YearMonth endExclusive) {
        Map<String, Map<YearMonth, Double>> series = new LinkedHashMap<>();
        if (station.featureCols.size() == 1) return series;
        for (String column : station.featureCols.subList(1, station.featureCols.size()))
            series.put(column, new LinkedHashMap<>());
        try (Connection connection = connect(station.database);
             PreparedStatement statement = connection.prepareStatement(factorSql(station))) {
            statement.setString(1, station.id);
            statement.setDate(2, Date.valueOf(first.atDay(1)));
            statement.setDate(3, Date.valueOf(endExclusive.atDay(1)));
            try (ResultSet rows = statement.executeQuery()) {
                java.util.Set<YearMonth> months = new java.util.HashSet<>();
                while (rows.next()) {
                    Date date = rows.getDate(1);
                    if (date == null) throw new IllegalStateException("气候因子月份为空");
                    YearMonth month = YearMonth.from(date.toLocalDate());
                    if (!months.add(month)) throw new IllegalStateException("气候因子表存在重复月份: " + month);
                    for (int col = 2; col <= station.featureCols.size(); col++) {
                        double value = rows.getDouble(col);
                        if (!rows.wasNull() && Double.isFinite(value))
                            series.get(station.featureCols.get(col - 1)).put(month, value);
                    }
                }
            }
        } catch (java.sql.SQLException ex) {
            throw new IllegalStateException("气候因子数据库读取失败: " + ex.getMessage(), ex);
        }
        return series;
    }

    static String factorSql(LongTermPythonConfiguration.Station station) {
        List<String> factors = station.featureCols.subList(1, station.featureCols.size());
        return "SELECT FACTOR_MONTH" + (factors.isEmpty() ? "" : "," + String.join(",", factors))
                + " FROM LTP_CLIMATE_FACTOR_MONTH WHERE STATION_ID=? AND FACTOR_MONTH>=?"
                + " AND FACTOR_MONTH<? ORDER BY FACTOR_MONTH";
    }

    static void validateTrainingHistory(LongTermPythonConfiguration.Station station, List<String> rows) {
        if (!station.historyStart.isEmpty() && (rows.size() < 2
                || !rows.get(1).startsWith(station.historyStart + "-01,")))
            throw new IllegalStateException(station.name + "新模型需要保留从" + station.historyStart
                    + "开始的连续训练历史；不能截断后重新拟合标准化参数，请补齐数据或由模型方提供固定标准化器");
    }

    Connection connect(String database) throws java.sql.SQLException {
        return LongTermPythonDatabase.connect(database);
    }

    static final class PreparedHistory {
        final List<String> rows;
        final List<String> warnings;
        final List<String> estimatedOceanMonths = new ArrayList<>();
        PreparedHistory(List<String> rows, List<String> warnings) {
            this.rows = rows;
            this.warnings = warnings;
        }
    }

    private Map<String, Object> result(LongTermPythonConfiguration.Station station, YearMonth start,
                                       List<String> history, Path csv, Path similarCsv, boolean modelProvidesRanking) throws IOException {
        List<String> lines = Files.readAllLines(csv, StandardCharsets.UTF_8);
        if (lines.size() != 13) throw new IllegalStateException("模型结果应包含12个月，实际" + (lines.size() - 1));
        String[] columns = lines.get(0).replace("\uFEFF", "").split(",", -1);
        int monthIndex = Arrays.asList(columns).indexOf("forecast_month");
        int flowIndex = Arrays.asList(columns).indexOf("corrected_forecast");
        int actualIndex = Arrays.asList(columns).indexOf("actual_inflow");
        int informerIndex = Arrays.asList(columns).indexOf("informer_forecast");
        int analogIndex = Arrays.asList(columns).indexOf("analog_forecast");
        if (monthIndex < 0 || flowIndex < 0 || informerIndex < 0 || analogIndex < 0)
            throw new IllegalStateException("模型结果缺少必要字段");
        Map<Integer, List<Double>> byMonth = new LinkedHashMap<Integer, List<Double>>();
        Map<Integer, List<Double>> volumeByMonth = new LinkedHashMap<Integer, List<Double>>();
        Map<YearMonth, Double> historic = new LinkedHashMap<YearMonth, Double>();
        String[] header = history.get(0).replace("\uFEFF", "").split(",", -1);
        int timeColumn = Arrays.asList(header).indexOf("time"), inflowColumn = Arrays.asList(header).indexOf("inflow");
        for (int i = 1; i < history.size(); i++) {
            String[] cells = history.get(i).split(",", -1);
            YearMonth month = YearMonth.from(LocalDate.parse(cells[timeColumn]));
            if (!month.isBefore(start)) continue;
            double flow = Double.parseDouble(cells[inflowColumn]);
            historic.put(month, flow);
            if (month.getYear() < start.getYear() - 5 || month.getYear() >= start.getYear()) continue;
            if (!byMonth.containsKey(month.getMonthValue())) byMonth.put(month.getMonthValue(), new ArrayList<Double>());
            if (!volumeByMonth.containsKey(month.getMonthValue())) volumeByMonth.put(month.getMonthValue(), new ArrayList<Double>());
            byMonth.get(month.getMonthValue()).add(flow);
            volumeByMonth.get(month.getMonthValue()).add(monthVolume(flow, month));
        }
        List<Map<String, Object>> rows = new ArrayList<Map<String, Object>>();
        List<String> warnings = new ArrayList<>();
        Map<YearMonth, Double> observed = optionalData("实测流量", () -> readInflows(station),
                Collections.emptyMap(), warnings);
        double totalVolume = 0;
        for (int i = 1; i < lines.size(); i++) {
            String[] cells = lines.get(i).split(",", -1);
            YearMonth month = YearMonth.parse(cells[monthIndex]);
            if (!month.equals(start.plusMonths(i - 1))) throw new IllegalStateException("模型返回月份不连续");
            double flow = Double.parseDouble(cells[flowIndex]);
            if (!Double.isFinite(flow) || flow < 0) throw new IllegalStateException("模型返回非法流量: " + month);
            double volume = monthVolume(flow, month);
            totalVolume += volume;
            List<Double> samples = byMonth.get(month.getMonthValue());
            Double mean = samples != null && samples.size() == 5 ? average(samples) : null;
            List<Double> volumeSamples = volumeByMonth.get(month.getMonthValue());
            Double meanVolume = volumeSamples != null && volumeSamples.size() == 5 ? average(volumeSamples) : null;
            Double lastYear = historic.get(month.minusYears(1));
            Double actual = observed.get(month);
            Map<String, Object> row = new LinkedHashMap<String, Object>();
            row.put("month", month.toString()); row.put("forecastFlow", flow);
            row.put("actualFlow", actual);
            row.put("actualVolume", actual == null ? null : monthVolume(actual, month));
            row.put("forecastVolume", volume); row.put("historicalMeanFlow", mean);
            row.put("historicalMeanVolume", meanVolume);
            row.put("fiveYearMeanFlow", mean); row.put("fiveYearMeanVolume", meanVolume);
            row.put("lastYearFlow", lastYear);
            row.put("lastYearVolume", lastYear == null ? null : monthVolume(lastYear, month.minusYears(1)));
            row.put("anomalyFlow", mean == null ? null : flow - mean);
            row.put("anomalyVolume", meanVolume == null ? null : volume - meanVolume);
            row.put("accuracy", null);
            row.put("informerForecast", cells[informerIndex].isEmpty() ? null : Double.parseDouble(cells[informerIndex]));
            row.put("analogForecast", cells[analogIndex].isEmpty() ? null : Double.parseDouble(cells[analogIndex]));
            rows.add(row);
        }
        Map<String, Object> summary = new LinkedHashMap<String, Object>();
        summary.put("totalForecastVolume", totalVolume);
        summary.put("volumeUnit", "亿m³");
        summary.put("rainfallLast3Months", optionalData("累计降雨", () -> rainfall(station, start), null, warnings));
        summary.put("rainfallIsTest", station.rainfallTest);
        summary.put("rainfallStart", start.minusMonths(3).toString());
        summary.put("rainfallEnd", start.minusMonths(1).toString());
        summary.put("averageStartYear", start.getYear() - 5);
        summary.put("averageEndYear", start.getYear() - 1);
        summary.put("accuracyLastYear", null);
        Map<String, Object> response = new LinkedHashMap<String, Object>();
        response.put("stationId", station.id); response.put("stationName", station.name);
        response.put("timeType", "month"); response.put("forecastStart", start.toString());
        response.put("horizonMonths", 12); response.put("summary", summary);
        response.put("factorRanking", modelProvidesRanking ? Collections.emptyList() : optionalData("因子关联排名", () -> factorRanking(station), Collections.emptyList(), warnings));
        response.put("factorDetails", optionalData("因子逐月详情", () -> factorDetails(station, start, history), Collections.emptyList(), warnings));
        response.put("warnings", warnings);
        historic.putAll(observed);
        response.put("similarYears", similarYears(similarCsv, historic));
        List<Map<String, Object>> currentProcess = new ArrayList<>();
        for (int offset = -12; offset < 12; offset++) {
            YearMonth month = start.plusMonths(offset);
            Map<String, Object> point = new LinkedHashMap<>();
            point.put("month", month.toString()); point.put("flow", observed.get(month));
            point.put("forecastFlow", offset < 0 ? null : rows.get(offset).get("forecastFlow"));
            currentProcess.add(point);
        }
        response.put("currentProcess", currentProcess);
        response.put("rows", rows);
        roundFlows(response);
        return response;
    }

    List<Map<String, Object>> factorRanking(LongTermPythonConfiguration.Station station) {
        LongTermPythonConfiguration.Settings settings = configuration.load();
        List<Map<String, Object>> result = new ArrayList<Map<String, Object>>();
        List<String> rankingCodes = new ArrayList<>();
        for (String key : settings.factorScores.keySet())
            if (key.startsWith(station.id + ":")) rankingCodes.add(key.substring(station.id.length() + 1));
        boolean stationRanking = !rankingCodes.isEmpty();
        for (String code : stationRanking ? rankingCodes : station.featureCols) {
            if ("inflow".equals(code)) continue;
            LongTermPythonConfiguration.FactorScore score = settings.factorScores.get(stationRanking ? station.id + ":" + code : code);
            if (score == null) throw new IllegalStateException("站点配置缺少气象因子评分: " + code);
            Map<String, Object> factor = new LinkedHashMap<String, Object>();
            factor.put("code", code);
            factor.put("name", settings.factorNames.getOrDefault(code, code));
            factor.put("combinedScore", score.combinedScore);
            factor.put("pearsonAbsolute", score.pearsonAbsolute);
            factor.put("bestLagMonths", score.bestLagMonths);
            result.add(factor);
        }
        result.sort((left, right) -> Double.compare((Double) right.get("combinedScore"), (Double) left.get("combinedScore")));
        return result;
    }

    private List<Map<String, Object>> factorDetails(LongTermPythonConfiguration.Station station,
                                                   YearMonth start, List<String> history) {
        List<String> columns = Arrays.asList(history.get(0).split(",", -1));
        Map<String, String> names = configuration.load().factorNames;
        List<Map<String, Object>> details = new ArrayList<>();
        for (String code : station.featureCols) {
            if ("inflow".equals(code)) continue;
            int column = columns.indexOf(code);
            List<Map<String, Object>> values = new ArrayList<>();
            for (int i = 1; i < history.size(); i++) {
                String[] cells = history.get(i).split(",", -1);
                YearMonth month = YearMonth.from(LocalDate.parse(cells[0]));
                if (month.isBefore(start.minusMonths(12)) || !month.isBefore(start)) continue;
                Map<String, Object> point = new LinkedHashMap<>();
                point.put("month", month.toString()); point.put("value", Double.parseDouble(cells[column]));
                values.add(point);
            }
            Map<String, Object> factor = new LinkedHashMap<>();
            factor.put("code", code); factor.put("name", names.getOrDefault(code, code));
            factor.put("source", "LTP_CLIMATE_FACTOR_MONTH"); factor.put("displayDecimals", 3);
            factor.put("values", values); details.add(factor);
        }
        return details;
    }

    private List<Map<String, Object>> similarYears(Path csv, Map<YearMonth, Double> historic) throws IOException {
        if (!Files.isRegularFile(csv)) return Collections.emptyList();
        List<String> lines = Files.readAllLines(csv, StandardCharsets.UTF_8);
        List<Map<String, Object>> result = new ArrayList<Map<String, Object>>();
        Map<String, Double> modelFlows = new LinkedHashMap<>();
        Map<String, List<Map<String, Object>>> modelFactorHistory = new LinkedHashMap<>();
        Map<String, String> factorNames = configuration.load().factorNames;
        for (String filename : new String[]{"similarHistoryCsv.csv", "similarFutureCsv.csv"}) {
            Path details = csv.getParent().resolve(filename);
            if (!Files.isRegularFile(details)) continue;
            List<String> detailLines = Files.readAllLines(details, StandardCharsets.UTF_8);
            if (detailLines.isEmpty()) continue;
            List<String> fields = Arrays.asList(detailLines.get(0).replace("\uFEFF", "").split(",", -1));
            int rankColumn = fields.indexOf("rank"), flowColumn = fields.indexOf("inflow");
            int dateColumn = fields.indexOf("history_month");
            if (dateColumn < 0) dateColumn = fields.indexOf("forecast_month");
            if (rankColumn < 0 || flowColumn < 0 || dateColumn < 0) continue;
            for (int row = 1; row < detailLines.size(); row++) {
                String[] cells = detailLines.get(row).split(",", -1);
                if (!cells[flowColumn].isEmpty()) modelFlows.put(cells[rankColumn] + ":" + cells[dateColumn], Double.parseDouble(cells[flowColumn]));
                if ("similarHistoryCsv.csv".equals(filename)) {
                    Map<String, Object> point = new LinkedHashMap<>();
                    point.put("month", cells[dateColumn]);
                    Map<String, Object> factors = new LinkedHashMap<>();
                    for (String code : factorNames.keySet()) {
                        int column = fields.indexOf(code);
                        if (column >= 0 && !cells[column].isEmpty()) factors.put(code, Double.parseDouble(cells[column]));
                    }
                    point.put("factors", factors);
                    modelFactorHistory.computeIfAbsent(cells[rankColumn], key -> new ArrayList<>()).add(point);
                }
            }
        }
        for (int i = 1; i < lines.size(); i++) {
            String[] cells = lines.get(i).split(",", -1);
            if (cells.length < 5) continue;
            YearMonth analogStart = YearMonth.parse(cells[2]);
            List<Map<String, Object>> process = new ArrayList<Map<String, Object>>();
            for (int step = -12; step < 12; step++) {
                YearMonth month = analogStart.plusMonths(step);
                Map<String, Object> point = new LinkedHashMap<String, Object>();
                point.put("monthOffset", step); point.put("month", month.toString());
                String key = cells[1] + ":" + month;
                point.put("flow", modelFlows.containsKey(key) ? modelFlows.get(key) : historic.get(month));
                process.add(point);
            }
            Map<String, Object> item = new LinkedHashMap<String, Object>();
            item.put("year", analogStart.getYear());
            item.put("analogStart", analogStart.toString());
            item.put("rank", Integer.parseInt(cells[1]));
            item.put("distance", Double.parseDouble(cells[3]));
            item.put("weight", Double.parseDouble(cells[4]));
            item.put("process", process);
            item.put("factorHistory", modelFactorHistory.getOrDefault(cells[1], Collections.emptyList()));
            result.add(item);
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    private static void roundFlows(Object node) {
        if (node instanceof Map) {
            Map<String, Object> map = (Map<String, Object>) node;
            for (Map.Entry<String, Object> entry : map.entrySet()) {
                String key = entry.getKey();
                Object value = entry.getValue();
                if (value instanceof Number && (key.endsWith("Flow") || "flow".equals(key)
                        || "informerForecast".equals(key) || "analogForecast".equals(key))) {
                    double number = ((Number) value).doubleValue();
                    entry.setValue(java.math.BigDecimal.valueOf(number)
                            .round(new java.math.MathContext(3, java.math.RoundingMode.HALF_UP)));
                } else roundFlows(value);
            }
        } else if (node instanceof List) for (Object child : (List<?>) node) roundFlows(child);
    }

    private Map<YearMonth, Double> readInflows(LongTermPythonConfiguration.Station station) {
        return readInflows(station, false);
    }

    private Map<YearMonth, Double> readInflows(LongTermPythonConfiguration.Station station, boolean retainMissing) {
        Map<YearMonth, Double> values = new LinkedHashMap<>();
        try (Connection db = connect(station.database);
             PreparedStatement ps = db.prepareStatement("SELECT TIME,V FROM " + station.monthTable + " WHERE SENID=? ORDER BY TIME")) {
            ps.setString(1, station.inflowSenid);
            try (ResultSet rows = ps.executeQuery()) {
                while (rows.next()) {
                    double value = rows.getDouble(2);
                    boolean missing = rows.wasNull() || !Double.isFinite(value) || value < 0;
                    if (missing && !retainMissing) continue;
                    YearMonth month = YearMonth.from(rows.getDate(1).toLocalDate()).minusMonths(1);
                    if (values.containsKey(month)) throw new IllegalStateException(station.monthTable + "存在重复月入库值: " + month);
                    values.put(month, missing ? null : value);
                }
            }
            return values;
        } catch (java.sql.SQLException ex) { throw new IllegalStateException("月入库流量读取失败: " + ex.getMessage(), ex); }
    }

    private Double rainfall(LongTermPythonConfiguration.Station station, YearMonth start) {
        if (station.rainfallSenid == null || station.rainfallSenid.trim().isEmpty()) return null;
        try (Connection db = connect(station.database);
             PreparedStatement ps = db.prepareStatement("SELECT TIME,V FROM " + station.monthTable + " WHERE SENID=? AND TIME>=? AND TIME<? ORDER BY TIME")) {
            ps.setString(1, station.rainfallSenid);
            ps.setDate(2, Date.valueOf(start.minusMonths(2).atDay(1)));
            ps.setDate(3, Date.valueOf(start.plusMonths(1).atDay(1)));
            Map<YearMonth, Double> months = new LinkedHashMap<>();
            try (ResultSet rows = ps.executeQuery()) {
                while (rows.next()) {
                    double value = rows.getDouble(2);
                    if (rows.wasNull() || !Double.isFinite(value) || value < 0) return null;
                    YearMonth month = YearMonth.from(rows.getDate(1).toLocalDate()).minusMonths(1);
                    if (months.put(month, value) != null) return null;
                }
            }
            if (months.size() != 3) return null;
            return months.values().stream().mapToDouble(Double::doubleValue).sum();
        } catch (java.sql.SQLException ex) { throw new IllegalStateException("月降雨量读取失败: " + ex.getMessage(), ex); }
    }

    private static Calendar monthCalendar(YearMonth month) {
        Calendar calendar = Calendar.getInstance();
        calendar.clear();
        calendar.set(month.getYear(), month.getMonthValue() - 1, 1);
        return calendar;
    }
    private static double monthVolume(double flow, YearMonth month) {
        return flow * month.lengthOfMonth() * 86400 / 100000000.0;
    }
    private static Double average(List<Double> values) {
        if (values == null || values.isEmpty()) return null;
        double sum = 0;
        for (Double value : values) sum += value;
        return sum / values.size();
    }
    static <T> T optionalData(String label, java.util.function.Supplier<T> read, T empty, List<String> warnings) {
        try { return read.get(); }
        catch (RuntimeException ex) {
            warnings.add(label + "读取失败，预报结果已保留");
            org.slf4j.LoggerFactory.getLogger(LongTermPythonService.class).warn(label + "读取失败", ex);
            return empty;
        }
    }

    String latestFeatureMonth(LongTermPythonConfiguration.Station station) {
        Map<YearMonth, Double> inflows = readInflows(station);
        Map<String, Map<YearMonth, Double>> samples = readSampleHistory(station);
        YearMonth limit = YearMonth.now().plusMonths(1);
        YearMonth first = historyFirst(station, inflows, samples, limit);
        List<String> ignoredWarnings = new ArrayList<>();
        ModelHistorySamples.supplement(station.name + "/inflow", inflows, samples.get("inflow"), first, limit, ignoredWarnings);
        inflows.keySet().removeIf(month -> !month.isBefore(limit));
        if (inflows.isEmpty()) return null;
        YearMonth latest = Collections.max(inflows.keySet());
        Map<String, Map<YearMonth, Double>> factors = readFactorSeries(station, first, latest.plusMonths(1));
        for (Map.Entry<String, Map<YearMonth, Double>> entry : factors.entrySet())
            ModelHistorySamples.supplement(station.name + "/" + entry.getKey(), entry.getValue(), samples.get(entry.getKey()),
                    first, latest.plusMonths(1), ignoredWarnings);
        for (Map<YearMonth, Double> values : factors.values()) {
            if (values.isEmpty()) return null;
            YearMonth end = Collections.max(values.keySet());
            if (end.isBefore(latest)) latest = end;
        }
        if (station.featureCols.size() > 1 && java.time.temporal.ChronoUnit.MONTHS.between(first, latest) + 1 < 12) return null;
        MonthlyLinearFill.fill(station.name + "/inflow", inflows, first, latest.plusMonths(1), ignoredWarnings);
        for (Map.Entry<String, Map<YearMonth, Double>> entry : factors.entrySet())
            MonthlyLinearFill.fill(station.name + "/" + entry.getKey(), entry.getValue(),
                    first, latest.plusMonths(1), ignoredWarnings);
        return latest.toString();
    }
    private static void deleteWork(Path work) {
        try (java.util.stream.Stream<Path> paths = Files.walk(work)) {
            paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                try { Files.deleteIfExists(path); } catch (IOException ignored) { }
            });
        } catch (IOException ignored) { }
    }
}
