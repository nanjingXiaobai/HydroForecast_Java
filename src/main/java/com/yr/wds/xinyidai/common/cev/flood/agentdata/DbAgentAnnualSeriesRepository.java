package com.yr.wds.xinyidai.common.cev.flood.agentdata;

import com.nari.slsd.hps.dbmgr.conf.DBManager;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Repository;

import java.util.Calendar;
import java.util.Collections;
import java.util.List;

/** 直接从 WDS 四张历史尺度表读取 V 和 AVGV，不在接口内重新聚合。 */
@Repository
public class DbAgentAnnualSeriesRepository implements AgentAnnualSeriesRepository {
    private static final List<String> ALLOWED_TABLES = java.util.Arrays.asList(
            "HOURDB", "DAYDB", "DAY10DB", "MONTHDB");
    private final String database;

    public DbAgentAnnualSeriesRepository(
            @Value("${agent.data.annual.database:wds}") String database) {
        this.database = database;
    }

    @Override
    public java.util.Map<Integer, Double> queryMultiYearAverage(String tableName, String sensorId) {
        boolean tenDay = "DISPATCHGRAPH".equals(tableName);
        if (!tenDay && !"YAVGFLUX".equals(tableName)) {
            throw new IllegalArgumentException("不支持的多年平均表：" + tableName);
        }
        int count = tenDay ? 36 : 12;
        String prefix = tenDay ? "Z" : "M";
        java.util.StringJoiner columns = new java.util.StringJoiner(", ");
        java.util.StringJoiner periods = new java.util.StringJoiner(", ");
        for (int i = 1; i <= count; i++) {
            columns.add(prefix + i);
            periods.add(prefix + i + " AS '" + i + "'");
        }
        String sql = "SELECT period_no, avg_value FROM (SELECT " + columns + " FROM "
                + tableName + " WHERE CENID = ?) UNPIVOT INCLUDE NULLS "
                + "(avg_value FOR period_no IN (" + periods + "))";
        List<AgentMultiYearAverageValue> rows = DBManager.executeSql(sql,
                AgentMultiYearAverageValue.class, new Object[]{sensorId}, database);
        java.util.Map<Integer, Double> result = new java.util.LinkedHashMap<Integer, Double>();
        if (rows != null) for (AgentMultiYearAverageValue row : rows) {
            int period = Integer.parseInt(row.getPeriod());
            if (result.containsKey(period)) {
                throw new IllegalStateException(tableName + "存在重复CENID：" + sensorId);
            }
            result.put(period, row.getValue());
        }
        return result;
    }

    @Override
    public List<AgentAnnualValue> query(String tableName, String sensorId,
                                        Calendar beginInclusive, Calendar endExclusive) {
        if (!ALLOWED_TABLES.contains(tableName)) {
            throw new IllegalArgumentException("不支持的年度数据表：" + tableName);
        }
        String sql = "SELECT SENID AS SENSORID, TIME AS DATATIME, "
                + "V AS VALUE, AVGV AS AVERAGEVALUE FROM " + tableName
                + " WHERE SENID = ? AND TIME >= ? AND TIME < ? ORDER BY TIME";
        List<AgentAnnualValue> rows = DBManager.executeSql(sql, AgentAnnualValue.class,
                new Object[]{sensorId, beginInclusive, endExclusive}, database);
        return rows == null ? Collections.<AgentAnnualValue>emptyList() : rows;
    }
}
