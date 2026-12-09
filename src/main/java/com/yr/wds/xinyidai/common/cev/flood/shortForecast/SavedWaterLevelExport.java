package com.yr.wds.xinyidai.common.cev.flood.shortForecast;

import com.nari.slsd.hydro.backend.unified.base.util.RSTime;
import com.nari.slsd.hydro.backend.unified.constant.EnumConstant.HFForeResType;
import com.nari.slsd.hydro.backend.unified.dbi.HFDatabaseDoc;
import com.nari.slsd.hydro.backend.unified.dobj.ADXLD;
import com.nari.slsd.rsdss.resources.StringConstant;

import java.math.BigDecimal;
import java.util.*;

/**
 * 结果管理导出的已保存水位序列。只读取所选成果，不重算、不读取当前用户会话的水位。
 * 供应商 getSingleResultList 将 ADXLD.D 统一按流量命名并取三位有效数字，
 * 因此水位直接读取同一成果的原始明细，避免 350.126 被导出成 350。
 */
final class SavedWaterLevelExport {
    private SavedWaterLevelExport() { }

    /** 同批成果按断面、模型、降雨情景及是否校正匹配；不拿上限水位填倾向值流量。 */
    static Map<String, String> findMatchingWater(Map<String, String> flow,
                                                List<Map<String, String>> indexes) {
        String flowType = enumName(flow.get("预报结果类型"));
        if (flowType == null) return null;
        Map<String, String> match = null;
        for (Map<String, String> candidate : indexes) {
            if (!Objects.equals(flow.get("预报断面"), candidate.get("预报断面"))
                    || !Objects.equals(flow.get(StringConstant.ModelSchemeName), candidate.get(StringConstant.ModelSchemeName))) continue;
            String waterType = enumName(candidate.get("预报结果类型"));
            if (waterType == null || !waterType.endsWith("ZCal")) continue;
            String equivalentFlow = waterType.replace("ZCal", "QCal");
            if (flowType.equals(equivalentFlow) || flowType.equals(equivalentFlow.replace("Out", ""))) {
                // 同一断面模型出现多条候选时不随意取第一条，避免导出错配水位。
                if (match != null) return null;
                match = candidate;
            }
        }
        return match;
    }

    private static String enumName(String description) {
        if (description == null) return null;
        for (HFForeResType type : HFForeResType.values()) {
            if (description.equals(HFForeResType.getForeResTypeDescription(type))) return type.name();
        }
        return null;
    }

    /** 保留原表行列顺序，仅按时间关联追加水位；没有对应保存值时留空。 */
    static void appendColumn(Map<String, List<List<String>>> target,
                             Map<String, List<List<String>>> water) {
        Map<String, String> byTime = new HashMap<>();
        if (water != null) {
            for (List<String> row : water.get("tableData")) byTime.put(row.get(0), row.get(2));
        }
        List<List<String>> headers = new ArrayList<>(target.get("tableHeader"));
        headers.add(Collections.singletonList("计算水位(m)"));
        List<List<String>> data = new ArrayList<>();
        for (List<String> row : target.get("tableData")) {
            List<String> copy = new ArrayList<>(row);
            copy.add(byTime.get(row.get(0)));
            data.add(copy);
        }
        target.put("tableHeader", headers);
        target.put("tableData", data);
    }

    static boolean isWaterLevel(String description) {
        if (description == null) return false;
        // 优先匹配供应商枚举的描述，兼容窗口配置对水位系列描述的改名。
        for (HFForeResType type : HFForeResType.values()) {
            if (type.name().endsWith("ZCal")
                    && description.equals(HFForeResType.getForeResTypeDescription(type))) return true;
        }
        return description.contains("水位");
    }

    static Map<String, List<List<String>>> read(Map<String, String> index,
                                               String floodId, int databaseType) {
        String id = index.get(StringConstant.forecastId);
        List<ADXLD> rows;
        if (databaseType == 2) {
            rows = HFDatabaseDoc.readAdxldListByST(floodId, id);
        } else {
            Calendar makeTime;
            Calendar baseTime;
            try {
                makeTime = RSTime.transStrToTime(index.get(StringConstant.ForecastMakeTimeString),
                        RSTime.RSTimeFormat.LINE, true);
                baseTime = RSTime.transStrToTime(index.get(StringConstant.ForecastBaseTimeString),
                        RSTime.RSTimeFormat.LINE, true);
            } catch (Exception ex) {
                throw new IllegalArgumentException("水位成果的制作时间或依据时间格式不正确", ex);
            }
            rows = HFDatabaseDoc.readAdxldList(makeTime, id, baseTime);
        }
        return buildTable(rows);
    }

    /** 按时间导出保存值；缺测保持空白，不能把无水位记录补成 0。 */
    static Map<String, List<List<String>>> buildTable(List<ADXLD> rows) {
        List<List<String>> headers = Arrays.asList(Collections.singletonList("时间"),
                Collections.singletonList("预报降雨(mm)"), Collections.singletonList("计算水位(m)"));
        List<ADXLD> sorted = new ArrayList<>();
        if (rows != null) {
            for (ADXLD row : rows) {
                if (row != null && row.getDt() != null) sorted.add(row);
            }
        }
        sorted.sort(Comparator.comparing(ADXLD::getDt));
        List<List<String>> data = new ArrayList<>();
        for (ADXLD row : sorted) {
            data.add(Arrays.asList(RSTime.transTimeToStr(row.getDt(), RSTime.RSTimeFormat.LINE, true),
                    number(row.getFp()), number(row.getD())));
        }
        Map<String, List<List<String>>> table = new LinkedHashMap<>();
        table.put("tableHeader", headers);
        table.put("tableData", data);
        return table;
    }

    private static String number(Double value) {
        return value == null || !Double.isFinite(value) ? null
                : BigDecimal.valueOf(value).stripTrailingZeros().toPlainString();
    }
}
