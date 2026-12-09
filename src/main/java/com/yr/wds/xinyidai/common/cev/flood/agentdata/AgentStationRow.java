package com.yr.wds.xinyidai.common.cev.flood.agentdata;

/** HFSchemeConf 中的预报断面及其已配置数据源。 */
public class AgentStationRow {
    private String objectId;
    private String objectName;
    private String parentId;
    private String basinName;
    private String inflowSensorId;
    private String outflowSensorId;
    private String waterLevelSensorId;
    private String areaRainfallSensorId;

    public String getObjectId() { return objectId; }
    public void setObjectId(String objectId) { this.objectId = objectId; }
    public String getObjectName() { return objectName; }
    public void setObjectName(String objectName) { this.objectName = objectName; }
    public String getParentId() { return parentId; }
    public void setParentId(String parentId) { this.parentId = parentId; }
    public String getBasinName() { return basinName; }
    public void setBasinName(String basinName) { this.basinName = basinName; }
    public String getInflowSensorId() { return inflowSensorId; }
    public void setInflowSensorId(String inflowSensorId) { this.inflowSensorId = inflowSensorId; }
    public String getOutflowSensorId() { return outflowSensorId; }
    public void setOutflowSensorId(String outflowSensorId) { this.outflowSensorId = outflowSensorId; }
    public String getWaterLevelSensorId() { return waterLevelSensorId; }
    public void setWaterLevelSensorId(String waterLevelSensorId) { this.waterLevelSensorId = waterLevelSensorId; }
    public String getAreaRainfallSensorId() { return areaRainfallSensorId; }
    public void setAreaRainfallSensorId(String areaRainfallSensorId) { this.areaRainfallSensorId = areaRainfallSensorId; }
}
