package com.yr.wds.xinyidai.common.cev.flood.chongqingdatang.latestforecast;

import com.nari.slsd.hps.dbmgr.conf.DBManager;
import com.nari.slsd.hydro.backend.HFWebService;
import com.nari.slsd.hydro.backend.unified.base.util.RSTime.RSTimeType;
import com.nari.slsd.hydro.backend.unified.dobj.ADXLD;
import com.nari.slsd.hydro.backend.unified.dobj.HFIdx;
import com.nari.slsd.hydro.backend.unified.dobj.HFRunConSet;
import com.yr.wds.xinyidai.common.cev.flood.shortForecast.FloodResults;
import org.springframework.stereotype.Repository;
import java.util.*;

@Repository
public class DbLatestForecastDataSource implements LatestForecastDataSource {
    private static final String FIELDS = "ADID,YBT,YBDT,YBNUM,TIMETYPE,TIMESPAN,BFP,BADJ,HFFL,FXT,"
            + "HL_1,HL_3,HL_5,HL_7,S1,S2,BREC,FPAREA,YBR,BPUB,SCHNAME,FOREOBJNAME,SECNAME,MODELNAME,RESTYPE,FORECASTTYPE";

    @Override
    public HFIdx latest(String code, String object, String station, Calendar asOf) {
        // 与现有站点预报过程查询一致：YBDT 制作时间，YBT 依据时间；严格限定点号和电站。
        String sql = "SELECT " + FIELDS + " FROM (SELECT " + FIELDS
                + " FROM HFIDX WHERE ADID=? AND FOREOBJNAME=? AND SECNAME=?"
                + " AND YBDT<=? AND YBT<=? ORDER BY YBDT DESC,YBT DESC) WHERE ROWNUM=1";
        return single(query(sql, HFIdx.class, new Object[]{code, object, station, asOf, asOf}));
    }

    @Override
    public HFIdx exact(String code, String object, String station, Calendar ybt, Calendar ybdt) {
        return single(query("SELECT " + FIELDS
                + " FROM HFIDX WHERE ADID=? AND FOREOBJNAME=? AND SECNAME=? AND YBT=? AND YBDT=?",
                HFIdx.class, new Object[]{code, object, station, ybt, ybdt}));
    }

    private HFIdx single(List<HFIdx> rows) {
        if (rows == null) throw new IllegalStateException("成果索引查询未返回有效结果");
        if (rows.size() > 1) throw new IllegalStateException("同一成果键存在重复索引");
        return rows.isEmpty() ? null : rows.get(0);
    }

    @Override
    public List<ADXLD> points(HFIdx plan) {
        List<ADXLD> rows = query("SELECT ADID,T,DT,D,S,FP,YBDT FROM ADXLD"
                + " WHERE ADID=? AND T=? AND YBDT=? ORDER BY DT ASC", ADXLD.class,
                new Object[]{plan.getAdid(), plan.getYbt(), plan.getYbdt()});
        if (rows == null) throw new IllegalStateException("成果过程查询未返回有效结果");
        return rows;
    }

    protected <T> List<T> query(String sql, Class<T> type, Object[] parameters) {
        return DBManager.executeSql(sql, type, parameters, "wds");
    }

    @Override
    public Map<String, Double> observed(String user, String scheme, String object, String station) {
        HFWebService service = FloodResults.hfWebService;
        if (service == null || service.forecastMap.get(user) == null)
            throw new IllegalStateException("实测降雨会话未初始化或已过期");
        HFRunConSet run = service.getRunconset(user);
        if (run == null || run.getTimeType() != RSTimeType.RSHour || run.getTimeStep() != 1)
            throw new IllegalStateException("实测降雨会话必须为1小时时段");
        // 原组件按出口断面上游单元面积加权，不将某个雨量站点雨量冒充流域面雨量。
        List<Map<String, Object>> rows = service.getOutSecRainDataMap(user, scheme, 1, false, true);
        Map<String, Double> result = new TreeMap<>();
        if (rows == null) throw new IllegalStateException("实测降雨查询未返回有效结果");
        for (Map<String, Object> row : rows) {
            if (!object.equals(row.get("foreObj")) || !station.equals(row.get("name"))) continue;
            if (!(row.get("time") instanceof Calendar)) continue;
            String time = LatestForecastService.format((Calendar) row.get("time"));
            if (result.containsKey(time)) throw new IllegalStateException("实测降雨存在重复时段");
            result.put(time, LatestForecastService.number(row.get("v")));
        }
        return result;
    }
}
