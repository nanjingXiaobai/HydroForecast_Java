package com.yr.wds.xinyidai.common.cev.flood.shortForecast;

import com.nari.slsd.hps.dbmgr.conf.DBManager;
import com.nari.slsd.hydro.backend.unified.base.util.RSTime;
import com.nari.slsd.hydro.backend.unified.dobj.HPSTimeDoubleValue;
import java.util.Calendar;
import java.util.List;

/** 直接查询断面对应的区域雨量测点，不使用模型计算的区间雨量。 */
class StationRegionRainfallReader {
    List<HPSTimeDoubleValue> read(String pointId, Calendar begin, Calendar end, RSTime.RSTimeType type) {
        String mark = queryMark(type);
        return DBManager.getTable(mark, HPSTimeDoubleValue.class,
                new Object[]{new Long[]{Long.valueOf(pointId)}, begin, end});
    }

    static String queryMark(RSTime.RSTimeType type) {
        if (type == RSTime.RSTimeType.RSHour) return "hf_read_hourdb_v";
        if (type == RSTime.RSTimeType.RSDay) return "hf_read_daydb_v";
        throw new IllegalArgumentException("区域面雨量数据库查询只支持小时或日方案");
    }

    static String pointId(String outSecId) {
        try {
            long id = Long.parseLong(outSecId == null ? "" : outSecId.trim());
            if (id <= 0) throw new IllegalArgumentException();
            return Long.toString(Math.addExact(id, 5000L));
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("当前断面的outSecId必须是可加5000的有效数字点号");
        }
    }
}
