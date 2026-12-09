package com.yr.wds.xinyidai.common.cev.flood.agentdata;

import com.yr.wds.xinyidai.common.cev.flood.agentdata.AgentRainfallConfiguration.Target;

import java.util.Calendar;
import java.util.List;

/** 调用供应商预报内核取得已经计算完成的面雨量。 */
public interface AgentSupplierRainfallGateway {
    List<AgentSupplierRainfallPoint> query(int days, String schemeName,
                                           Target target, String rainSourceName);

    List<AgentSupplierRainfallPoint> queryHistorical(int days, String schemeName,
                                                     Target target);

    /**
     * 复用单站结果页 getSecObservedListMap，取得按供应商方案规整的历史实况序列。
     */
    default List<AgentSupplierObservedPoint> queryHistoricalObserved(
            int days, String schemeName, AgentStationRow station, String indicator,
            Calendar beginTime, Calendar endTime) {
        throw new UnsupportedOperationException("当前供应商网关不支持单站历史实况查询");
    }

    /** 按供应商出断面历史面雨量逐站取值，并按相同时次累计成上下游区间值。 */
    default List<AgentSupplierRainfallPoint> queryHistoricalCascadeInterval(
            int days, String schemeName, String basinName,
            AgentCascadeRainfallRange range) {
        throw new UnsupportedOperationException("当前供应商网关不支持历史梯级区间面雨量");
    }

    /** 按原单站成果中的面雨量逐站取值，并按相同时次累计成上下游区间值。 */
    default List<AgentSupplierRainfallPoint> queryCascadeInterval(
            int days, String schemeName, String basinName,
            AgentCascadeRainfallRange range, String rainSourceName) {
        throw new UnsupportedOperationException("当前供应商网关不支持梯级区间面雨量");
    }
}
