package com.yr.wds.xinyidai.common.cev.flood.agentdata;

import java.util.Calendar;

/** 供应商返回的单个面雨量时次。 */
public final class AgentSupplierRainfallPoint {
    private final Calendar time;
    private final double value;

    public AgentSupplierRainfallPoint(Calendar time, double value) {
        this.time = (Calendar) time.clone();
        this.value = value;
    }

    public Calendar getTime() { return (Calendar) time.clone(); }
    public double getValue() { return value; }
}
