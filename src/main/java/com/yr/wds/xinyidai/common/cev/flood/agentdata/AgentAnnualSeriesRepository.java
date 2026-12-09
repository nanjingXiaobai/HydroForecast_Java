package com.yr.wds.xinyidai.common.cev.flood.agentdata;

import java.util.Calendar;
import java.util.List;

/** 智能体年度多尺度入库流量的只读数据访问能力。 */
public interface AgentAnnualSeriesRepository {
    default java.util.Map<Integer, Double> queryMultiYearAverage(String tableName, String sensorId) {
        return java.util.Collections.emptyMap();
    }
    List<AgentAnnualValue> query(String tableName, String sensorId,
                                 Calendar beginInclusive, Calendar endExclusive);
}
