package com.yr.wds.xinyidai.common.cev.flood.shortForecast;

import com.nari.slsd.hps.dbmgr.conf.DBManager;
import com.nari.slsd.hydro.backend.unified.base.util.RSTime;
import com.nari.slsd.hydro.backend.unified.dobj.HFRunConSet;
import com.nari.slsd.hydro.backend.unified.dobj.HPSTimeDoubleValue;
import java.util.*;

/** 方案没有匹配站时，在原实况请求中按地图完整点号批量读取，不改动模型和原表头。 */
final class MapStationRainfall {
    static Map<Long, Map<String, Double>> read(Set<String> ids, HFRunConSet run, int step) {
        if (step <= 0 || run.getTimeStep() <= 0 || ids.size() > 500) return Collections.emptyMap();
        Calendar begin = RSTime.add((Calendar) run.getShowBTime().clone(), run.getTimeType(), 1 - run.getTimeStep());
        String mark = StationRegionRainfallReader.queryMark(run.getTimeType());
        List<HPSTimeDoubleValue> rows = DBManager.getTable(mark, HPSTimeDoubleValue.class,
                new Object[]{ids.toArray(new String[0]), begin, (Calendar) run.getHisDBETime().clone()});
        Map<String, List<HPSTimeDoubleValue>> grouped = new HashMap<>();
        if (rows != null) for (HPSTimeDoubleValue row : rows) {
            if (row != null && ids.contains(row.getId())) {
                grouped.computeIfAbsent(row.getId(), k -> new ArrayList<>()).add(row);
            }
        }
        Map<Long, Map<String, Double>> result = new HashMap<>();
        grouped.forEach((id, values) -> StationRainfallQuery.databaseRainfall(values, id, run, step)
                .forEach((time, rain) -> {
                    if (rain != null && rain >= 0) result.computeIfAbsent(time, k -> new HashMap<>()).put(id, rain);
                }));
        return result;
    }
}
