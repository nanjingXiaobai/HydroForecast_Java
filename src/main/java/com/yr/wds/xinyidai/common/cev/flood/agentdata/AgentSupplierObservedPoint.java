package com.yr.wds.xinyidai.common.cev.flood.agentdata;

import java.util.Calendar;

/** 供应商单站结果页返回的一个已规整实况时次。 */
public final class AgentSupplierObservedPoint {
    private final Calendar time;
    private final double value;

    public AgentSupplierObservedPoint(Calendar time, double value) {
        this.time = (Calendar) time.clone();
        this.value = value;
    }

    public Calendar getTime() { return (Calendar) time.clone(); }
    public double getValue() { return value; }
}
