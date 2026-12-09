package com.yr.wds.xinyidai.common.cev.flood.agentdata;

import java.util.Calendar;

/** HOURDB/DAYDB/DAY10DB/MONTHDB 的统一只读记录。 */
public class AgentAnnualValue {
    private String sensorId;
    private Calendar dataTime;
    private Double value;
    private Double averageValue;

    public String getSensorId() { return sensorId; }
    public void setSensorId(String sensorId) { this.sensorId = sensorId; }
    public Calendar getDataTime() { return dataTime; }
    public void setDataTime(Calendar dataTime) { this.dataTime = dataTime; }
    public Double getValue() { return value; }
    public void setValue(Double value) { this.value = value; }
    public Double getAverageValue() { return averageValue; }
    public void setAverageValue(Double averageValue) { this.averageValue = averageValue; }
}
