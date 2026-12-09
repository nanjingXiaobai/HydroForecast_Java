package com.yr.wds.xinyidai.common.cev.flood.shortForecast;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ResultSchemeTimeTypeTest {
    final Map<String,Object> hour = Collections.singletonMap("时间类型", "小时");
    final Map<String,Object> day = Collections.singletonMap("时间类型", "日");
    final List<Map<String,Object>> rows = Arrays.asList(day, hour, Collections.emptyMap(), hour);

    @Test void allPreservesLegacyRowsAndOrder() {
        for (String type : Arrays.asList(null, "", "全部"))
            assertSame(rows, FloodResults.filterResultSchemeTimeType(rows, type));
    }
    @Test void hourFiltersOnlyMatchingRows() {
        assertEquals(Arrays.asList(hour, hour), FloodResults.filterResultSchemeTimeType(rows, "小时"));
    }
    @Test void dayFiltersOnlyMatchingRows() {
        assertEquals(Collections.singletonList(day), FloodResults.filterResultSchemeTimeType(rows, "日"));
    }
    @Test void noMatchIsEmpty() {
        assertTrue(FloodResults.filterResultSchemeTimeType(Collections.singletonList(hour), "日").isEmpty());
    }
}
