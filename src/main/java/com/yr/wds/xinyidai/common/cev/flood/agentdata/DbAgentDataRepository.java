package com.yr.wds.xinyidai.common.cev.flood.agentdata;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Repository;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 从生产预报方案配置解析智能体可查询的电站和测点。 */
@Repository
public class DbAgentDataRepository implements AgentDataRepository {
    private final String schemeFile;
    private final String schemeTimeType;

    public DbAgentDataRepository(
            @Value("${agent.data.station.scheme-file:${service.auto-forecast.scheme-file:conf/forecast/HFSchemeConf.xml}}") String schemeFile,
            @Value("${agent.data.station.scheme-time-type:RSHour}") String schemeTimeType) {
        this.schemeFile = schemeFile;
        this.schemeTimeType = schemeTimeType;
    }

    @Override
    public List<AgentStationRow> findStationByName(String stationName) {
        Document document = parseScheme();
        Element scheme = findScheme(document);
        Map<String, List<AgentStationRow>> stationsByName =
                new LinkedHashMap<String, List<AgentStationRow>>();
        for (Element basin : directChildren(scheme, "basin")) {
            for (Element section : sections(basin)) {
                String elementName = section.getTagName();
                String nameField = "outSection".equals(elementName) ? "outSecName" : "interSecName";
                String idField = "outSection".equals(elementName) ? "outSecId" : "interSecId";
                String configuredName = text(section, nameField);
                if (configuredName.isEmpty()) continue;
                AgentStationRow row = buildStation(basin, section, idField, nameField);
                List<AgentStationRow> rows = stationsByName.get(configuredName);
                if (rows == null) {
                    rows = new ArrayList<AgentStationRow>();
                    stationsByName.put(configuredName, rows);
                }
                if (!containsStation(rows, row)) rows.add(row);
            }
        }
        String resolvedName = AgentConfigurationNameMatcher.resolve(stationName,
                stationsByName.keySet(), "预报断面", "电站", "水库", "断面", "区间", "站");
        List<AgentStationRow> matches = stationsByName.get(resolvedName);
        return matches == null ? Collections.<AgentStationRow>emptyList() : matches;
    }

    @Override
    public List<AgentStationRow> findInflowStationByName(String stationName) {
        Document document = parseScheme();
        Element scheme = findScheme(document);
        Map<String, List<AgentStationRow>> stationsByForeObjName =
                new LinkedHashMap<String, List<AgentStationRow>>();
        for (Element basin : directChildren(scheme, "basin")) {
            NodeList foreObjs = basin.getElementsByTagName("foreObj");
            for (int i = 0; i < foreObjs.getLength(); i++) {
                Element foreObj = (Element) foreObjs.item(i);
                String foreObjName = text(foreObj, "name");
                Element outSection = selectedOutSection(foreObj);
                if (foreObjName.isEmpty() || outSection == null) continue;
                AgentStationRow row = buildStation(
                        basin, outSection, "outSecId", "outSecName");
                List<AgentStationRow> rows = stationsByForeObjName.get(foreObjName);
                if (rows == null) {
                    rows = new ArrayList<AgentStationRow>();
                    stationsByForeObjName.put(foreObjName, rows);
                }
                if (!containsStation(rows, row)) rows.add(row);
            }
        }
        String resolvedName = AgentConfigurationNameMatcher.resolve(stationName,
                stationsByForeObjName.keySet(), "电站", "预报电站", "电站", "水库", "断面", "站");
        List<AgentStationRow> matches = stationsByForeObjName.get(resolvedName);
        if (matches != null && !matches.isEmpty()) return matches;
        return findStationByName(stationName);
    }

    /** foreObj 的出断面实际位于被选中的 modelScheme 下，不是 foreObj 的直接子节点。 */
    private Element selectedOutSection(Element foreObj) {
        Element fallback = null;
        for (Element modelScheme : directChildren(foreObj, "modelScheme")) {
            List<Element> outSections = directChildren(modelScheme, "outSection");
            if (outSections.isEmpty()) continue;
            if (fallback == null) fallback = outSections.get(0);
            if (Boolean.parseBoolean(text(modelScheme, "isSelected"))) return outSections.get(0);
        }
        if (fallback != null) return fallback;
        NodeList outSections = foreObj.getElementsByTagName("outSection");
        return outSections.getLength() == 0 ? null : (Element) outSections.item(0);
    }

    private boolean containsStation(List<AgentStationRow> rows, AgentStationRow candidate) {
        String key = stationKey(candidate);
        for (AgentStationRow row : rows) if (key.equals(stationKey(row))) return true;
        return false;
    }

    private AgentStationRow buildStation(Element basin, Element section,
                                         String idField, String nameField) {
        AgentStationRow row = new AgentStationRow();
        row.setObjectId(text(section, idField));
        row.setObjectName(text(section, nameField));
        row.setParentId(text(basin, "bsnId"));
        row.setBasinName(text(basin, "bsnName"));
        Element source = selectedDataSource(section);
        if (source != null) {
            row.setInflowSensorId(validId(text(source, "flowid")));
            row.setOutflowSensorId(validId(text(source, "outflowID")));
            row.setWaterLevelSensorId(validId(text(source, "staqeID")));
        }
        row.setAreaRainfallSensorId(validId(text(section, "areaRainfallId")));
        return row;
    }

    private Element selectedDataSource(Element section) {
        for (Element vector : directChildren(section, "HFDataSourceVec")) {
            Element first = null;
            for (Element source : directChildren(vector, "HFDataSource")) {
                if (first == null) first = source;
                if (Boolean.parseBoolean(text(source, "isSelected"))) return source;
            }
            return first;
        }
        return null;
    }

    private List<Element> sections(Element basin) {
        List<Element> result = new ArrayList<Element>();
        addDescendants(basin, "outSection", result);
        addDescendants(basin, "interSection", result);
        return result;
    }

    private void addDescendants(Element parent, String tagName, List<Element> result) {
        NodeList nodes = parent.getElementsByTagName(tagName);
        for (int i = 0; i < nodes.getLength(); i++) result.add((Element) nodes.item(i));
    }

    private String stationKey(AgentStationRow row) {
        return value(row.getObjectId()) + '|' + value(row.getObjectName()) + '|'
                + value(row.getInflowSensorId()) + '|' + value(row.getOutflowSensorId()) + '|'
                + value(row.getWaterLevelSensorId());
    }

    private String value(String value) { return value == null ? "" : value; }

    private String validId(String value) {
        return value == null || value.trim().isEmpty() || "-99".equals(value.trim())
                ? null : value.trim();
    }

    private Document parseScheme() {
        try {
            File file = new File(schemeFile);
            if (!file.isAbsolute()) file = new File(System.getProperty("user.dir"), schemeFile);
            if (!file.isFile()) throw new IllegalStateException("预报方案配置文件不存在：" + file.getPath());
            return secureFactory().newDocumentBuilder().parse(file);
        } catch (IllegalStateException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException("预报方案配置读取失败：" + ex.getMessage(), ex);
        }
    }

    private Element findScheme(Document document) {
        for (Element scheme : directChildren(document.getDocumentElement(), "scheme")) {
            if (schemeTimeType.equals(text(scheme, "timeType"))) return scheme;
        }
        throw new IllegalStateException("HFSchemeConf.xml中没有" + schemeTimeType + "方案");
    }

    private DocumentBuilderFactory secureFactory() throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance(
                "com.sun.org.apache.xerces.internal.jaxp.DocumentBuilderFactoryImpl",
                DbAgentDataRepository.class.getClassLoader());
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        factory.setXIncludeAware(false);
        factory.setExpandEntityReferences(false);
        return factory;
    }

    private List<Element> directChildren(Element parent, String name) {
        List<Element> result = new ArrayList<Element>();
        NodeList nodes = parent.getChildNodes();
        for (int i = 0; i < nodes.getLength(); i++) {
            Node node = nodes.item(i);
            if (node.getNodeType() == Node.ELEMENT_NODE && name.equals(node.getNodeName())) {
                result.add((Element) node);
            }
        }
        return result;
    }

    private String text(Element parent, String childName) {
        for (Element element : directChildren(parent, childName)) {
            return element.getTextContent() == null ? "" : element.getTextContent().trim();
        }
        return "";
    }

}
