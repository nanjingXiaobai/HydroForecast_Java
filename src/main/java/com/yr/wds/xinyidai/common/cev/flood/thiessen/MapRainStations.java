package com.yr.wds.xinyidai.common.cev.flood.thiessen;

import java.util.Set;

/** 实况接口只读取后台已启用地图的站号，不接收客户端提供的测点清单。 */
public interface MapRainStations {
    Set<String> supplementaryIds(String mapId, String step);
}
