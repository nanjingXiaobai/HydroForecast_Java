package com.yr.wds.xinyidai.common.cev.flood.agentdata;

import java.util.List;

/** 智能体水情接口所需的只读数据访问能力。 */
public interface AgentDataRepository {
    List<AgentStationRow> findStationByName(String stationName);

    /**
     * 按预报对象名称解析电站的出口断面入库测点。
     *
     * <p>默认回退旧断面查找，便于已有测试和其他实现保持兼容；生产 XML 实现会优先
     * 使用 foreObj.name 对应的直接 outSection，避免“二滩”同时命中入库、出库断面。</p>
     */
    default List<AgentStationRow> findInflowStationByName(String stationName) {
        return findStationByName(stationName);
    }
}
