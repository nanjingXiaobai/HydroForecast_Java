package com.yr.wds.xinyidai.common.cev.flood.longtermpython;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.sql.*;
import java.time.Instant;
import java.time.YearMonth;
import java.util.*;

/** Site-specific WDS/DM persistence. No result files or startup DDL. */
@Service
public class LongTermPythonResultStore {
    private final LongTermPythonConfiguration configuration;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, Map<String, Object>> drafts = new LinkedHashMap<>();

    public LongTermPythonResultStore(LongTermPythonConfiguration configuration) { this.configuration = configuration; }

    public synchronized Map<String, Object> draft(Map<String, Object> result) {
        String id = UUID.randomUUID().toString();
        Map<String, Object> copy = new LinkedHashMap<>(result);
        copy.put("calculationId", id); copy.put("saved", false);
        drafts.put(id, copy);
        if (drafts.size() > 200) drafts.remove(drafts.keySet().iterator().next());
        return copy;
    }

    public synchronized Map<String, Object> save(String calculationId, String forecaster) {
        Map<String, Object> draft = drafts.get(calculationId);
        if (draft == null) throw new IllegalArgumentException("计算结果不存在或服务已重启，请重新计算");
        LongTermPythonConfiguration.Station station = station(String.valueOf(draft.get("stationId")));
        Map<String, Object> saved = new LinkedHashMap<>(draft);
        saved.remove("calculationId");
        saved.put("id", UUID.randomUUID().toString()); saved.put("saved", true);
        saved.put("savedAt", Instant.now().toString()); saved.put("forecaster", forecaster);
        String version = String.valueOf(draft.getOrDefault("modelVersion", "V2.0"));
        String modelDescription = "Informer " + version + " + 历史相似年订正";
        if ("simple_seasonal".equals(draft.get("modelType")))
            modelDescription = ("log_annual_harmonic".equals(draft.get("modelMethod")) ? "年度周期曲线 " : "历史同月均值 ") + version;
        saved.put("modelDesc", modelDescription);
        String sql = "INSERT INTO LTP_FORECAST_RESULT (ID,STATION_ID,STATION_NAME,FORECAST_START,TIME_TYPE,HORIZON_MONTHS,MODEL_DESC,FORECASTER,SAVED_AT,RESULT_JSON) VALUES (?,?,?,?,?,?,?,?,?,?)";
        try (Connection db = LongTermPythonDatabase.connect(station.database); PreparedStatement ps = db.prepareStatement(sql)) {
            ps.setString(1, String.valueOf(saved.get("id"))); ps.setString(2, station.id); ps.setString(3, station.name);
            ps.setDate(4, java.sql.Date.valueOf(YearMonth.parse(String.valueOf(saved.get("forecastStart"))).atDay(1)));
            ps.setString(5, "month"); ps.setInt(6, 12); ps.setString(7, String.valueOf(saved.get("modelDesc")));
            ps.setString(8, forecaster); ps.setTimestamp(9, Timestamp.from(Instant.parse(String.valueOf(saved.get("savedAt")))));
            String json = mapper.writeValueAsString(saved);
            ps.setCharacterStream(10, new java.io.StringReader(json), json.length());
            ps.executeUpdate();
            drafts.remove(calculationId);
            return saved;
        } catch (Exception ex) { throw new IllegalStateException("预报结果保存到WDS/DM失败: " + ex.getMessage(), ex); }
    }

    public Map<String, Object> detail(String id) {
        validateId(id);
        try (Connection db = connection(); PreparedStatement ps = db.prepareStatement("SELECT RESULT_JSON FROM LTP_FORECAST_RESULT WHERE ID=?")) {
            ps.setString(1, id);
            try (ResultSet rows = ps.executeQuery()) {
                if (!rows.next()) throw new IllegalArgumentException("预报结果不存在: " + id);
                return mapper.readValue(rows.getCharacterStream(1), new TypeReference<Map<String, Object>>() { });
            }
        } catch (SQLException ex) { throw new IllegalStateException("预报结果读取失败: " + ex.getMessage(), ex); }
        catch (java.io.IOException ex) { throw new IllegalStateException("预报结果JSON损坏", ex); }
    }

    public Map<String, Object> list(String stationId, String forecastStart, String forecaster,
                                    String searchTimeType, String dateStart, String dateEnd, int page, int pageSize) {
        if (page < 1 || pageSize < 1 || pageSize > 200) throw new IllegalArgumentException("分页参数不合法");
        StringBuilder where = new StringBuilder(" WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (stationId != null && !stationId.trim().isEmpty()) { where.append(" AND STATION_ID=?"); args.add(stationId); }
        if (forecastStart != null && !forecastStart.trim().isEmpty()) {
            where.append(" AND FORECAST_START=?"); args.add(java.sql.Date.valueOf(YearMonth.parse(forecastStart).atDay(1)));
        }
        if (forecaster != null && !forecaster.trim().isEmpty()) { where.append(" AND FORECASTER LIKE ?"); args.add("%" + forecaster + "%"); }
        if (dateStart != null && !dateStart.trim().isEmpty()) {
            if ("created".equals(searchTimeType)) { where.append(" AND SAVED_AT>=?"); args.add(Timestamp.valueOf(dateStart + " 00:00:00")); }
            else { where.append(" AND FORECAST_START>=?"); args.add(java.sql.Date.valueOf(dateStart)); }
        }
        if (dateEnd != null && !dateEnd.trim().isEmpty()) {
            if ("created".equals(searchTimeType)) { where.append(" AND SAVED_AT<?"); args.add(Timestamp.valueOf(java.time.LocalDate.parse(dateEnd).plusDays(1).atStartOfDay())); }
            else { where.append(" AND FORECAST_START<?"); args.add(java.sql.Date.valueOf(java.time.LocalDate.parse(dateEnd).plusDays(1))); }
        }
        String countSql = "SELECT COUNT(*) FROM LTP_FORECAST_RESULT" + where;
        String listSql = "SELECT ID,STATION_ID,STATION_NAME,FORECAST_START,TIME_TYPE,HORIZON_MONTHS,MODEL_DESC,FORECASTER,SAVED_AT FROM "
                + "(SELECT r.*, ROW_NUMBER() OVER (ORDER BY SAVED_AT DESC,ID DESC) rn FROM LTP_FORECAST_RESULT r" + where + ") WHERE rn>? AND rn<=? ORDER BY rn";
        try (Connection db = connection()) {
            long total;
            try (PreparedStatement ps = db.prepareStatement(countSql)) {
                bind(ps, args);
                try (ResultSet rows = ps.executeQuery()) { rows.next(); total = rows.getLong(1); }
            }
            List<Map<String, Object>> items = new ArrayList<>();
            try (PreparedStatement ps = db.prepareStatement(listSql)) {
                bind(ps, args); ps.setLong(args.size() + 1, (long) (page - 1) * pageSize);
                ps.setLong(args.size() + 2, (long) page * pageSize);
                try (ResultSet rows = ps.executeQuery()) {
                    while (rows.next()) {
                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("id", rows.getString(1)); item.put("stationId", rows.getString(2));
                        item.put("stationName", rows.getString(3)); item.put("forecastStart", YearMonth.from(rows.getDate(4).toLocalDate()).toString());
                        item.put("timeType", rows.getString(5)); item.put("horizonMonths", rows.getInt(6));
                        item.put("modelDesc", rows.getString(7)); item.put("forecaster", rows.getString(8));
                        item.put("savedAt", rows.getTimestamp(9).toInstant().toString()); items.add(item);
                    }
                }
            }
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("items", items); result.put("total", total); result.put("page", page); result.put("pageSize", pageSize);
            return result;
        } catch (SQLException ex) { throw new IllegalStateException("预报结果列表读取失败: " + ex.getMessage(), ex); }
    }

    public boolean delete(String id) {
        validateId(id);
        try (Connection db = connection(); PreparedStatement ps = db.prepareStatement("DELETE FROM LTP_FORECAST_RESULT WHERE ID=?")) {
            ps.setString(1, id); return ps.executeUpdate() > 0;
        } catch (SQLException ex) { throw new IllegalStateException("删除预报结果失败: " + ex.getMessage(), ex); }
    }

    private LongTermPythonConfiguration.Station station(String id) {
        LongTermPythonConfiguration.Settings settings = configuration.load();
        if (settings == null) throw new IllegalStateException("本现场未部署Python中长期预报配置");
        return settings.station(id);
    }
    private Connection connection() throws SQLException {
        LongTermPythonConfiguration.Settings settings = configuration.load();
        if (settings == null) throw new IllegalStateException("本现场未部署Python中长期预报配置");
        if (settings.stations.isEmpty()) throw new IllegalStateException("未配置电站");
        return LongTermPythonDatabase.connect(settings.stations.get(0).database);
    }
    private static void bind(PreparedStatement ps, List<Object> args) throws SQLException {
        for (int i = 0; i < args.size(); i++) ps.setObject(i + 1, args.get(i));
    }
    private static void validateId(String id) {
        try { UUID.fromString(id); } catch (Exception ex) { throw new IllegalArgumentException("结果ID格式错误"); }
    }
}
