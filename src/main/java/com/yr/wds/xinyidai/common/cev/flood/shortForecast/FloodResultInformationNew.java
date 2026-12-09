package com.yr.wds.xinyidai.common.cev.flood.shortForecast;

import cn.hutool.http.HttpStatus;
import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.nari.slsd.hps.dbmgr.conf.DBManager;
import com.nari.slsd.hydro.backend.HFWebService;
import com.nari.slsd.hydro.backend.unified.base.util.DataTransferUtil;
import com.nari.slsd.hydro.backend.unified.base.util.RSTime;
import com.nari.slsd.hydro.backend.unified.dobj.HFData;
import com.nari.slsd.hydro.backend.unified.dobj.HFIdx;
import com.nari.slsd.hydro.backend.unified.dobj.HF_INDEX;
import com.nari.slsd.rsdss.resources.StringConstant;
import com.yr.wds.xinyidai.common.cev.flood.util.Message;
import org.apache.commons.lang.StringUtils;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.File;
import java.math.BigInteger;
import java.util.Calendar;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;

/**
 * 智能体专用的已保存预报结果详情接口。
 *
 * <p>该实现与页面使用的 {@code flood_result_information} 完全隔离。供应商原接口优先从
 * ADXLD 读取 BS 保存的结果；当 CS 仅保存了 HFIDX/HFDATA 时，本实现再回退读取 HFDATA，
 * 并维持原接口的 top、buttom、tableHeader、tableData 返回结构。</p>
 */
public final class FloodResultInformationNew {

    private static final String TIME_STYLE = "Time";

    private FloodResultInformationNew() {
    }

    public static Message selectInformation(JSONObject params, int defaultType) {
        Map<String, Object> result = new LinkedHashMap<>();
        Map<String, Object> query = JSON.parseObject(params.toJSONString());

        if (isSavedResultTimeMissing(query)) {
            Map<String, Object> latestResultKey = getLatestSavedResultKey(query);
            if (latestResultKey == null) {
                return new Message().error(HttpStatus.HTTP_NOT_FOUND,
                        "未找到该预报员可用的最新预报结果，请传入预报制作时间和预报依据时间");
            }
            query.putAll(latestResultKey);
        }

        List<Map<String, String>> resultList = readIndexes(query, defaultType);
        result.put("top", resultList);

        Map<String, List<JSONObject>> detail = null;
        if (resultList != null && !resultList.isEmpty()) {
            detail = getResultDataByTime(JSONObject.parseObject(JSON.toJSONString(resultList.get(0))), defaultType);
        }
        result.put("buttom", detail);

        return new Message().ok(666, "success").addData("data", result);
    }

    /** 共用元数据补全，不读取首条明细，也不自动选择最新批次。 */
    static List<Map<String, String>> readIndexes(Map<String, Object> query, int defaultType) {
        List<Map<String, String>> rows = HFWebService.getSingleResultMapList(query, defaultType);
        fillMissingCsIndexMetadata(rows, query);
        fillMissingForecastSectionFromScheme(rows,
                new File(System.getProperty("user.dir"), "conf/forecast/HFSchemeConf.xml"),
                StringConstant.forecastId, StringConstant.forecastSection);
        fillMissingForecastObject(rows, stringValue(query.get(StringConstant.foreobjString)));
        return rows;
    }

    /**
     * 保留供应商 ADXLD 查询作为第一优先级；只有无明细时才兼容 CS 的 HFDATA。
     */
    public static Message selectResultDataByTime(JSONObject params, int defaultType) {
        if (params == null || StringUtils.isBlank(params.getString(StringConstant.forecastId))
                || StringUtils.isBlank(params.getString(StringConstant.ForecastMakeTimeString))) {
            return new Message().error(400, "请传入所选预报序列的预报点号和预报制作时间");
        }
        return new Message().ok(666, "success")
                .addData("data", getResultDataByTime(params, defaultType));
    }

    /** 列表默认明细与选中断面后的明细共用同一读取逻辑。 */
    static Map<String, List<JSONObject>> getResultDataByTime(JSONObject params, int defaultType) {
        Map<String, String> query = JSON.parseObject(params.toJSONString(), Map.class);
        String fldId = defaultType == 2 ? query.get("方案描述") : null;
        Object[] supplierResult = HFWebService.getSingleResultList(query, fldId, defaultType);

        Map<Calendar, Map<String, String>> dataMap = supplierDataMap(supplierResult);
        Map<String, String> defineMap = supplierDefineMap(supplierResult);

        if (dataMap == null || dataMap.isEmpty() || defineMap == null || defineMap.isEmpty()) {
            Object[] csResult = readCsHfData(query);
            dataMap = supplierDataMap(csResult);
            defineMap = supplierDefineMap(csResult);
        }

        return buildTableResult(dataMap, defineMap);
    }

    @SuppressWarnings("unchecked")
    private static Map<Calendar, Map<String, String>> supplierDataMap(Object[] result) {
        if (result == null || result.length < 1 || !(result[0] instanceof Map)) {
            return null;
        }
        return (Map<Calendar, Map<String, String>>) result[0];
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> supplierDefineMap(Object[] result) {
        if (result == null || result.length < 2 || !(result[1] instanceof Map)) {
            return null;
        }
        return (Map<String, String>) result[1];
    }

    /** 默认计算保存到 ADXLD，只读取精确键，不回退到其他来源的历史结果。 */
    static Map<String, List<JSONObject>> readDefaultSavedResult(JSONObject params) {
        Map<String, String> query = JSON.parseObject(params.toJSONString(), Map.class);
        Object[] saved = HFWebService.getSingleResultList(query, null, 0);
        return buildTableResult(supplierDataMap(saved), supplierDefineMap(saved));
    }

    private static Object[] readCsHfData(Map<String, String> query) {
        Object[] result = new Object[2];
        String adid = query.get(StringConstant.forecastId);
        String makeTime = query.get(StringConstant.ForecastMakeTimeString);
        if (StringUtils.isBlank(adid) || StringUtils.isBlank(makeTime)) {
            return result;
        }

        Calendar ybt;
        try {
            ybt = RSTime.transStrToTime(makeTime, RSTime.RSTimeFormat.LINE, true);
        } catch (Exception ex) {
            return result;
        }

        String sql = "SELECT " + HFData.strFields
                + " FROM HFDATA WHERE ADID = ? AND T = ? ORDER BY DT";
        List<HFData> rows = DBManager.executeSql(sql, HFData.class, new Object[]{adid, ybt}, "WDS");
        if (rows == null || rows.isEmpty()) {
            return result;
        }

        String rainKey = StringConstant.ForeRain + "(" + StringConstant.rainUnit + ")";
        String flowKey = StringConstant.forecastFlow + "(" + StringConstant.flowUnit + ")";
        Map<Calendar, Map<String, String>> dataMap = new LinkedHashMap<>();
        for (HFData row : rows) {
            if (row == null || row.getDt() == null) {
                continue;
            }
            Map<String, String> values = new LinkedHashMap<>();
            values.put(rainKey, row.getFp() == null ? null : DataTransferUtil.doubleFormat(row.getFp(), 1));
            values.put(flowKey, row.getD() == null ? null : DataTransferUtil.doubleFormatValid(row.getD(), 3));
            dataMap.put(row.getDt(), values);
        }

        if (dataMap.isEmpty()) {
            return result;
        }
        Map<String, String> defineMap = new LinkedHashMap<>();
        defineMap.put(rainKey, "rain");
        defineMap.put(flowKey, "flow");
        result[0] = dataMap;
        result[1] = defineMap;
        return result;
    }

    private static Map<String, List<JSONObject>> buildTableResult(
            Map<Calendar, Map<String, String>> dataMap,
            Map<String, String> defineMap) {
        Map<String, List<JSONObject>> result = new LinkedHashMap<>();
        List<JSONObject> tableHeader = new LinkedList<>();
        List<JSONObject> tableData = new LinkedList<>();

        JSONObject timeHeader = new JSONObject();
        timeHeader.put("prop", TIME_STYLE);
        timeHeader.put("label", "时间");
        tableHeader.add(timeHeader);

        if (defineMap != null) {
            for (Map.Entry<String, String> entry : defineMap.entrySet()) {
                JSONObject header = new JSONObject();
                header.put("prop", entry.getKey());
                header.put("label", entry.getKey());
                header.put("type", entry.getValue());
                tableHeader.add(header);
            }
        }

        if (dataMap != null) {
            for (Map.Entry<Calendar, Map<String, String>> entry : dataMap.entrySet()) {
                JSONObject row = entry.getValue() == null
                        ? new JSONObject()
                        : JSONObject.parseObject(JSON.toJSONString(entry.getValue()));
                row.put(TIME_STYLE,
                        RSTime.transTimeToStr(entry.getKey(), RSTime.RSTimeFormat.LINE, true));
                tableData.add(row);
            }
        }

        result.put("tableHeader", tableHeader);
        result.put("tableData", tableData);
        return result;
    }

    private static void fillMissingForecastObject(List<Map<String, String>> rows, String fallback) {
        if (rows == null || rows.isEmpty() || StringUtils.isBlank(fallback)) {
            return;
        }
        for (Map<String, String> row : rows) {
            if (row != null && StringUtils.isBlank(row.get(StringConstant.foreobjString))) {
                row.put(StringConstant.foreobjString, fallback);
            }
        }
    }

    /**
     * CS 旧版 HFIDX 不保存 SECNAME、MODELNAME；同一次保存写入的 HF_INDEX 中仍保留这些信息。
     * 通过 CS 原始 ADID 生成规则逐条匹配，避免仅按时间或列表顺序误配断面。
     */
    private static void fillMissingCsIndexMetadata(
            List<Map<String, String>> resultRows,
            Map<String, Object> query) {
        if (resultRows == null || resultRows.isEmpty()) {
            return;
        }
        Calendar makeTime = parseTime(query.get(StringConstant.ForecastMakeTimeString));
        Calendar baseTime = parseTime(query.get(StringConstant.ForecastBaseTimeString));
        String maker = stringValue(query.get(StringConstant.ForecastMakerString));
        if (makeTime == null || baseTime == null || StringUtils.isBlank(maker)) {
            return;
        }

        String sql = "SELECT " + HF_INDEX.strFields
                + " FROM HF_INDEX WHERE YBT = ? AND YBDT = ? AND YBR = ?"
                + " ORDER BY STCD, SCHCD, RESTYPE";
        List<HF_INDEX> indexes;
        try {
            indexes = DBManager.executeSql(sql, HF_INDEX.class,
                    new Object[]{makeTime, baseTime, maker}, "WDS");
        } catch (RuntimeException ex) {
            return;
        }
        if (indexes == null || indexes.isEmpty()) {
            return;
        }

        Map<String, HF_INDEX> indexByForecastId = new LinkedHashMap<>();
        for (HF_INDEX index : indexes) {
            String forecastId = buildLegacyForecastId(index);
            if (StringUtils.isNotBlank(forecastId)) {
                indexByForecastId.put(forecastId, index);
            }
        }

        for (Map<String, String> row : resultRows) {
            if (row == null) {
                continue;
            }
            HF_INDEX index = indexByForecastId.get(row.get(StringConstant.forecastId));
            if (index == null) {
                continue;
            }
            if (StringUtils.isBlank(row.get(StringConstant.forecastSection))) {
                String sectionName = extractLegacySectionName(index);
                if (StringUtils.isNotBlank(sectionName)) {
                    row.put(StringConstant.forecastSection, sectionName);
                }
            }
            if (StringUtils.isBlank(row.get(StringConstant.ModelSchemeName))
                    && StringUtils.isNotBlank(index.getSchname())) {
                row.put(StringConstant.ModelSchemeName, index.getSchname());
            }
        }
    }

    /** CS 未保存 HF_INDEX 时，用方案配置中的断面点号反查 HFIDX.ADID。 */
    static void fillMissingForecastSectionFromScheme(
            List<Map<String, String>> rows, File schemeFile,
            String forecastIdKey, String forecastSectionKey) {
        if (rows == null || rows.isEmpty() || schemeFile == null || !schemeFile.isFile()) {
            return;
        }
        boolean hasBlankSection = false;
        for (Map<String, String> row : rows) {
            if (row != null && StringUtils.isBlank(row.get(forecastSectionKey))) {
                hasBlankSection = true;
                break;
            }
        }
        if (!hasBlankSection) {
            return;
        }

        Map<BigInteger, String> sectionsById = new LinkedHashMap<>();
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance(
                    "com.sun.org.apache.xerces.internal.jaxp.DocumentBuilderFactoryImpl",
                    FloodResultInformationNew.class.getClassLoader());
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            Document document = factory.newDocumentBuilder().parse(schemeFile);
            NodeList modelSchemes = document.getElementsByTagName("modelScheme");
            for (int i = 0; i < modelSchemes.getLength(); i++) {
                Element modelScheme = (Element) modelSchemes.item(i);
                BigInteger schemeId = positiveInteger(directChildText(modelScheme, "modelSchID"));
                if (schemeId == null) {
                    continue;
                }
                addConfiguredSections(sectionsById, modelScheme, schemeId,
                        "outSection", "outSecId", "outSecName");
                addConfiguredSections(sectionsById, modelScheme, schemeId,
                        "interSection", "interSecId", "interSecName");
            }
        } catch (Exception ex) {
            return;
        }

        for (Map<String, String> row : rows) {
            if (row == null || StringUtils.isNotBlank(row.get(forecastSectionKey))) {
                continue;
            }
            BigInteger forecastId = positiveInteger(row.get(forecastIdKey));
            if (forecastId == null) {
                continue;
            }
            String sectionName = sectionsById.get(forecastId.divide(BigInteger.valueOf(100L)));
            if (StringUtils.isNotBlank(sectionName)) {
                row.put(forecastSectionKey, sectionName);
            }
        }
    }

    private static void addConfiguredSections(Map<BigInteger, String> sectionsById,
                                              Element modelScheme, BigInteger schemeId,
                                              String sectionTag, String idTag, String nameTag) {
        NodeList sections = modelScheme.getElementsByTagName(sectionTag);
        for (int i = 0; i < sections.getLength(); i++) {
            Element section = (Element) sections.item(i);
            BigInteger sectionId = positiveInteger(directChildText(section, idTag));
            String sectionName = directChildText(section, nameTag);
            if (sectionId == null || sectionId.compareTo(schemeId) <= 0
                    || StringUtils.isBlank(sectionName)) {
                continue;
            }
            // 供应商公式：ADID = 断面点号 * 10000 + 方案号 * 100 + 结果类型。
            // 先除去末两位结果类型，再匹配；无法从 ADID 唯一还原的断面不猜测。
            BigInteger idWithoutResultType = sectionId.multiply(BigInteger.valueOf(100L))
                    .add(schemeId);
            String existing = sectionsById.get(idWithoutResultType);
            if (existing == null || existing.equals(sectionName)) {
                sectionsById.put(idWithoutResultType, sectionName);
            } else {
                sectionsById.put(idWithoutResultType, "");
            }
        }
    }

    private static String directChildText(Element parent, String tag) {
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node child = children.item(i);
            if (child.getNodeType() == Node.ELEMENT_NODE && tag.equals(child.getNodeName())) {
                return child.getTextContent() == null ? "" : child.getTextContent().trim();
            }
        }
        return "";
    }

    private static BigInteger positiveInteger(String value) {
        if (StringUtils.isBlank(value)) {
            return null;
        }
        try {
            BigInteger parsed = new BigInteger(value.trim());
            return parsed.signum() > 0 ? parsed : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    /** 按 CS ForecastDoc 保存 HFIDX 时的原公式重建 ADID。 */
    static String buildLegacyForecastId(HF_INDEX index) {
        if (index == null || StringUtils.isBlank(index.getStcd()) || StringUtils.isBlank(index.getSchcd())) {
            return null;
        }
        try {
            BigInteger stationId = new BigInteger(index.getStcd().trim());
            BigInteger schemeId = new BigInteger(index.getSchcd().trim());
            BigInteger resultType = BigInteger.valueOf(index.getResType());
            BigInteger forecastId = stationId.compareTo(schemeId) > 0
                    ? stationId.multiply(BigInteger.valueOf(10000L))
                    .add(schemeId.multiply(BigInteger.valueOf(100L)))
                    .add(resultType)
                    : schemeId.multiply(BigInteger.valueOf(100L)).add(resultType);
            return forecastId.toString();
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    /** 从“断面名-模型方案名-数据名称-制作时间”中恢复断面名。 */
    static String extractLegacySectionName(HF_INDEX index) {
        if (index == null || StringUtils.isBlank(index.getForeschdesp())) {
            return null;
        }
        String description = index.getForeschdesp().trim();
        if (StringUtils.isNotBlank(index.getSchname())) {
            String separator = "-" + index.getSchname() + "-";
            int separatorIndex = description.indexOf(separator);
            if (separatorIndex > 0) {
                return description.substring(0, separatorIndex);
            }
        }
        int firstSeparator = description.indexOf('-');
        return firstSeparator > 0 ? description.substring(0, firstSeparator) : null;
    }

    private static Calendar parseTime(Object value) {
        String text = stringValue(value);
        if (StringUtils.isBlank(text)) {
            return null;
        }
        try {
            return RSTime.transStrToTime(text, RSTime.RSTimeFormat.LINE, true);
        } catch (Exception ex) {
            return null;
        }
    }

    private static String stringValue(Object value) {
        return value == null ? null : String.valueOf(value).trim();
    }

    private static boolean isSavedResultTimeMissing(Map<String, Object> query) {
        return isBlankMapValue(query, StringConstant.ForecastMakeTimeString)
                || isBlankMapValue(query, StringConstant.ForecastBaseTimeString);
    }

    private static boolean isBlankMapValue(Map<String, Object> query, String key) {
        Object value = query.get(key);
        return value == null || StringUtils.isBlank(String.valueOf(value));
    }

    private static Map<String, Object> getLatestSavedResultKey(Map<String, Object> request) {
        Object makerValue = request.get(StringConstant.ForecastMakerString);
        String maker = makerValue == null ? null : String.valueOf(makerValue).trim();
        if (StringUtils.isBlank(maker)) {
            return null;
        }

        String fields = HFIdx.strFields;
        String sql = "SELECT " + fields
                + " FROM (SELECT " + fields
                + " FROM HFIDX WHERE YBR = ? AND NVL(FORECASTTYPE, 0) = 0"
                + " ORDER BY YBT DESC, YBDT DESC) WHERE ROWNUM = 1";
        List<HFIdx> rows = DBManager.executeSql(sql, HFIdx.class, new Object[]{maker}, "WDS");
        if (rows == null || rows.isEmpty()) {
            return null;
        }

        HFIdx latest = rows.get(0);
        if (latest.getYbt() == null || latest.getYbdt() == null) {
            return null;
        }
        Map<String, Object> result = new HashMap<>();
        result.put(StringConstant.ForecastMakeTimeString,
                RSTime.transTimeToStr(latest.getYbt(), RSTime.RSTimeFormat.LINE, true));
        result.put(StringConstant.ForecastBaseTimeString,
                RSTime.transTimeToStr(latest.getYbdt(), RSTime.RSTimeFormat.LINE, true));
        result.put(StringConstant.ForecastMakerString, latest.getYbr());
        return result;
    }
}
