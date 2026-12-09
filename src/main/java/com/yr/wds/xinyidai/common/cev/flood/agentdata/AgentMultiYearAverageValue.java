package com.yr.wds.xinyidai.common.cev.flood.agentdata;

/** 供应商按声明顺序映射列；必须与多年均值SQL的时段编号、均值两列一致。 */
public class AgentMultiYearAverageValue {
    private String period;
    private Double value;

    public String getPeriod() { return period; }
    public void setPeriod(String period) { this.period = period; }
    public Double getValue() { return value; }
    public void setValue(Double value) { this.value = value; }
}
