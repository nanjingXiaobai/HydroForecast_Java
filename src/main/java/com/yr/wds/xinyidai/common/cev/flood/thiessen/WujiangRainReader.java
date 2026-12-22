package com.yr.wds.xinyidai.common.cev.flood.thiessen;

import com.nari.slsd.hps.dbmgr.conf.DBConfiguration;
import com.nari.slsd.hps.dbmgr.dao.ConnectionJDBC;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.sql.*;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.*;

/** 乌江小时库使用数字 SENID，日库保留完整站号。原区域按断面加 5000 的数字测点独立查询。 */
final class WujiangRainReader {
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    static Map<String, List<Map<String, Object>>> read(Collection<String> stationIds, String area,
                                                       LocalDateTime start, LocalDateTime end, boolean hourly) {
        Map<String, List<Map<String, Object>>> result = new HashMap<>();
        String service = DBConfiguration.getInstance().getServiceMark();
        try (Connection db = ConnectionJDBC.getInstance(service)) {
            if (db == null) throw new SQLException("未取得数据库连接");
            Set<String> points = new LinkedHashSet<>(stationIds);
            if (area != null) points.add(area);
            readRows(db, result, points, start, end, hourly);
            return result;
        } catch (SQLException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "乌江历史雨量查询失败，请检查数据源", e);
        }
    }

    static String table(boolean hourly) {
        return hourly ? "HOURDB" : "DAYDB";
    }

    static void readRows(Connection db, Map<String, List<Map<String, Object>>> out, Collection<String> ids,
                         LocalDateTime start, LocalDateTime end, boolean hourly) throws SQLException {
        if (ids.isEmpty()) return;
        String table = table(hourly);
        String sql = "SELECT SENID, TIME, V FROM " + table + " WHERE SENID IN (" +
                String.join(",", Collections.nCopies(ids.size(), "?")) + ") AND TIME >= ? AND TIME <= ?";
        Calendar calendar = Calendar.getInstance(TimeZone.getTimeZone(ZONE));
        try (PreparedStatement statement = db.prepareStatement(sql)) {
            statement.setQueryTimeout(25);
            int index = 1;
            for (String id : ids) {
                if (hourly) statement.setLong(index++, Long.parseLong(id));
                else statement.setString(index++, id);
            }
            statement.setTimestamp(index++, Timestamp.from(start.atZone(ZONE).toInstant()), calendar);
            statement.setTimestamp(index, Timestamp.from(end.atZone(ZONE).toInstant()), calendar);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    String id = rows.getString(1);
                    Timestamp time = rows.getTimestamp(2, calendar);
                    if (id == null || time == null) continue;
                    Map<String, Object> row = new HashMap<>();
                    row.put("time", time.toInstant().atZone(ZONE).toOffsetDateTime().toString());
                    row.put("v", rows.getBigDecimal(3));
                    out.computeIfAbsent(id.trim(), k -> new ArrayList<>()).add(row);
                }
            }
        }
    }
}
