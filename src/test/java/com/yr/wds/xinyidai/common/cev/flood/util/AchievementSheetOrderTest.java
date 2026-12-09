package com.yr.wds.xinyidai.common.cev.flood.util;
import com.alibaba.fastjson.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class AchievementSheetOrderTest {
    @Test void treeControlsOrderButNotMembership() {
        List<JSONObject> rows = new ArrayList<>();
        for(String name : Arrays.asList("鱼塘","站外一","角木塘","站外二","浩口")) {
            JSONObject row = new JSONObject(); row.put("name",name); rows.add(row);
        }
        List<JSONObject> before = new ArrayList<>(rows);
        ExcleUtils.orderAchievementSheets(rows, null);
        assertEquals(before, rows);
        ExcleUtils.orderAchievementSheets(rows, JSON.parseArray("[\"浩口\",\"角木塘\",\"浩口\",\"官庄\",\"鱼塘\"]"));
        assertEquals(Arrays.asList(before.get(4),before.get(2),before.get(0),before.get(1),before.get(3)),rows);
    }
}
