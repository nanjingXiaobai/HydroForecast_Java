package com.yr.wds.xinyidai.common.cev.flood.chongqingdatang.latestforecast;

import com.nari.slsd.hydro.backend.unified.dobj.ADXLD;
import com.nari.slsd.hydro.backend.unified.dobj.HFIdx;
import java.util.Calendar;
import java.util.List;
import java.util.Map;

/** 重庆大唐只读适配层，便于独立测试，不触发计算、保存或方案切换。 */
public interface LatestForecastDataSource {
    HFIdx latest(String sequenceCode, String foreObjName, String stationName, Calendar asOf);
    HFIdx exact(String sequenceCode, String foreObjName, String stationName, Calendar ybt, Calendar ybdt);
    List<ADXLD> points(HFIdx plan);
    Map<String, Double> observed(String userName, String schemeName, String foreObjName, String stationName);
}
