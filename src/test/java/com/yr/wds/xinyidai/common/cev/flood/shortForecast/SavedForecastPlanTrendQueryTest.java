package com.yr.wds.xinyidai.common.cev.flood.shortForecast;

import com.alibaba.fastjson.JSONObject;
import com.yr.wds.xinyidai.common.cev.flood.util.Message;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class SavedForecastPlanTrendQueryTest {
    static { com.nari.slsd.rsdss.resources.Language.setLocale(Locale.CHINA); }
    private static class Query extends SavedForecastPlanQuery {
        final List<Map<String, String>> rows = new ArrayList<>();
        final List<String> reads = new ArrayList<>();
        void add(String code, String model) {
            Map<String, String> row = new LinkedHashMap<>();
            row.put("预报点号", String.valueOf(rows.size() + 1));
            row.put("预报结果类型", code);
            row.put("预报断面", "示例水库");
            row.put("模型方案名称", model);
            row.put("时间类型", "小时");
            row.put("时间间隔", "1");
            rows.add(row);
        }
        @Override protected List<Map<String, String>> indexes(JSONObject plan, int type) { return rows; }
        @Override protected Points readPoints(Map<String, String> index) {
            reads.add(index.get("预报结果类型"));
            Points points = new Points("test");
            points.rows.add(point(parse("2026-11-23 09:00:00"), 1.2, 100.0));
            return points;
        }
        String filter;
        Message run() {
            return query(json("forecastMakeTime", "2026-11-23 08:10:00",
                    "forecastBaseTime", "2026-11-23 08:00:00", "forecaster", "张三",
                    "modelSchemeDescription", "方案甲", "modelName", filter), 0);
        }
        JSONObject detail() {
            Message response = run();
            assertEquals(true, response.getMeta().get("success"));
            return (JSONObject) response.getData().get("data");
        }
    }

    @Test void filtersOtherScenariosBeforeReadingDetails() {
        Query query = new Query();
        for (String prefix : Arrays.asList("m_FPAvg", "m_FPMax", "m_FPMin", "m_")) {
            for (String metric : Arrays.asList("RCQCal", "OutRCZCal", "OutRCQCal"))
                query.add(prefix + metric, "模型甲");
        }
        JSONObject detail = query.detail();
        assertEquals(Arrays.asList("m_FPAvgRCQCal", "m_FPAvgOutRCZCal", "m_FPAvgOutRCQCal"), query.reads);
        assertEquals(1, detail.getJSONArray("stations").size());
        JSONObject station = detail.getJSONArray("stations").getJSONObject(0);
        assertFalse(station.containsKey("scenario"));
        JSONObject point = station.getJSONArray("data").getJSONObject(0);
        for (String metric : Arrays.asList("flow", "waterLevel", "outflow"))
            assertEquals(100.0, point.getDoubleValue(metric));
        assertFalse(detail.containsKey("warnings"));
    }

    @Test void doesNotFillMissingTrendWaterLevelFromUpperResult() {
        Query query = new Query();
        query.add("m_FPAvgRCQCal", "模型甲");
        query.add("m_FPMaxOutRCZCal", "模型甲");
        JSONObject point = query.detail().getJSONArray("stations").getJSONObject(0)
                .getJSONArray("data").getJSONObject(0);
        assertNull(point.get("waterLevel"));
        assertEquals(1, query.reads.size());
    }

    @Test void existingPlanWithoutTrendReturnsEmptyWithWarning() {
        Query query = new Query();
        query.add("m_FPMaxRCQCal", "模型甲");
        query.add("m_FPMinRCQCal", "模型甲");
        query.add("m_RCQCal", "模型甲");
        JSONObject detail = query.detail();
        assertTrue(detail.getJSONArray("stations").isEmpty());
        assertTrue(detail.getJSONArray("warnings").contains("所选方案没有可返回的倾向值水位/流量成果"));
        assertTrue(query.reads.isEmpty());
    }

    @Test void keepsSeparateTrendModels() {
        Query query = new Query();
        query.add("m_FPAvgRCQCal", "模型甲");
        query.add("m_FPAvgRCQCal", "模型乙");
        JSONObject detail = query.detail();
        assertEquals(2, detail.getJSONArray("stations").size());
        for (Object item : detail.getJSONArray("stations"))
            assertEquals("倾向值", ((JSONObject) item).getString("scenario"));
    }

    @Test void selectsOnlyRequestedModelBeforeReadingDetails() {
        Query query = new Query();
        query.add("m_FPAvgRCQCal", "NQ方案");
        query.add("m_FPAvgOutRCZCal", "ND方案");
        query.filter = "ND方案";
        assertEquals(1, query.detail().getJSONArray("stations").size());
        assertEquals(Collections.singletonList("m_FPAvgOutRCZCal"), query.reads);
        query.filter = "NQ方案、ND方案";
        assertEquals(2, query.detail().getJSONArray("stations").size());
        query.filter = "未知方案";
        assertTrue(query.detail().getJSONArray("stations").isEmpty());
    }

    @Test void missingPlanStillReturns404() {
        assertEquals(404, new Query().run().getMeta().get("code"));
    }
}
