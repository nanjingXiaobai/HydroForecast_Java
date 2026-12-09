package com.yr.wds.xinyidai.common.cev.flood.agentdata;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** 从生产 HFSchemeConf/HFWindowConf 解析面雨量范围和未来雨源。 */
@Component
public class AgentRainfallConfiguration {
    private static final String FIXED_AGENT_RAIN_SOURCE = "省气象局_5km_3h10d";
    private final String schemeFile;
    private final String windowFile;

    public AgentRainfallConfiguration(
            @Value("${agent.data.forecast-rain.scheme-file:${service.auto-forecast.scheme-file:conf/forecast/HFSchemeConf.xml}}") String schemeFile,
            @Value("${agent.data.forecast-rain.window-file:${service.auto-forecast.window-file:conf/forecast/HFWindowConf.xml}}") String windowFile,
            @Value("${agent.data.forecast-rain.scheme-time-type:RSHour}") String schemeTimeType) {
        this.schemeFile = schemeFile;
        this.windowFile = windowFile;
    }

    /**
     * 只解析供应商查询需要的目标，不读取测点、更不在智能体接口内计算面雨量。
     * 短期和日方案的区间集合不同，因此方案时间类型必须由调用方明确传入。
     */
    public Target resolveSupplierTarget(String type, String name, String targetSchemeTimeType) {
        ScopeType scopeType = ScopeType.resolve(type);
        String scopeName = requireText(name, "name（流域或区间名称）不能为空");
        Document document = parse(schemeFile, "预报方案配置");
        Element scheme = findScheme(document, targetSchemeTimeType);
        List<Element> basins = directChildren(scheme, "basin");
        List<String> regionNames = new ArrayList<String>();
        for (Element basin : basins) {
            for (Element region : regions(basin)) regionNames.add(text(region, "regionName"));
        }
        if (ScopeType.isGenericRainfall(type)) {
            String basinMatch = AgentConfigurationNameMatcher.resolve(
                    scopeName, childTexts(basins, "bsnName"), "流域", "流域", "水系");
            String regionMatch = AgentConfigurationNameMatcher.resolve(
                    scopeName, regionNames, "区间", "区间");
            if (basinMatch != null && regionMatch != null) {
                if (scopeName.contains("流域") || scopeName.contains("水系")) {
                    scopeType = ScopeType.BASIN;
                } else if (scopeName.contains("区间")) {
                    scopeType = ScopeType.REGION;
                } else {
                    throw new IllegalArgumentException("面雨量名称同时匹配流域和区间，请明确传入"
                            + "type=流域面雨量或type=区间面雨量：" + scopeName);
                }
            }
            else if (basinMatch != null) scopeType = ScopeType.BASIN;
            else if (regionMatch != null) scopeType = ScopeType.REGION;
            else {
                throw new IllegalArgumentException("未在" + targetSchemeTimeType
                        + "方案中找到流域或区间：" + scopeName
                        + "；可用流域：" + joinNames(basins, "bsnName")
                        + "；可用区间：" + availableRegionNames(basins));
            }
        }
        if (scopeType == ScopeType.BASIN) {
            String resolvedName = AgentConfigurationNameMatcher.resolve(
                    scopeName, childTexts(basins, "bsnName"), "流域", "流域", "水系");
            if (resolvedName == null) {
                throw new IllegalArgumentException("未在" + targetSchemeTimeType + "方案中找到流域："
                        + scopeName + "；可用流域：" + joinNames(basins, "bsnName"));
            }
            Element basin = findByChildText(basins, "bsnName", resolvedName);
            return new Target(scopeType.label, resolvedName, resolvedName,
                    basin == null ? null : text(basin, "bsnId"),
                    basin == null ? null : text(basin, "bsnId"));
        }

        String resolvedName = AgentConfigurationNameMatcher.resolve(
                scopeName, regionNames, "区间", "区间");
        if (resolvedName == null) {
            throw new IllegalArgumentException("未在" + targetSchemeTimeType + "方案中找到区间："
                    + scopeName + "；可用区间：" + availableRegionNames(basins));
        }
        Set<String> basinNames = new LinkedHashSet<String>();
        String basinId = null;
        String regionId = null;
        for (Element basin : basins) {
            for (Element region : regions(basin)) {
                if (resolvedName.equals(text(region, "regionName"))) {
                    basinNames.add(text(basin, "bsnName"));
                    if (basinId == null) basinId = text(basin, "bsnId");
                    if (regionId == null) regionId = text(region, "regionId");
                }
            }
        }
        if (basinNames.size() != 1) {
            throw new IllegalStateException("区间在" + targetSchemeTimeType
                    + "方案中的所属流域不唯一：" + resolvedName);
        }
        return new Target(scopeType.label, resolvedName, basinNames.iterator().next(),
                regionId, basinId);
    }

    public RainSource resolveRainSource(String requestedName) {
        return resolveRainSource(requestedName, null);
    }

    public RainSource resolveRainSource(String requestedName, Integer forecastDays) {
        Document document = parse(windowFile, "预报窗口配置");
        List<Element> elements = descendants(document.getDocumentElement(), "HFWinFutureRainSource");
        if (elements.isEmpty()) throw new IllegalStateException("HFWindowConf.xml未配置未来降雨源");
        Element selected = null;
        // 智能体未来面雨量必须和现场页面的固定短期雨源保持一致。
        // rainSource 参数继续保留用于兼容已发布调用方，但不允许改变实际取数雨源。
        String requested = FIXED_AGENT_RAIN_SOURCE;
        for (Element element : elements) {
            if (requested.equals(text(element, "name"))) selected = element;
        }
        if (selected == null) {
            throw new IllegalStateException("未配置智能体固定未来雨源：" + requested
                    + "；可用雨源：" + joinNames(elements, "name"));
        }
        String unitType = text(selected, "unitType");
        try {
            return new RainSource(text(selected, "name"), Integer.parseInt(unitType),
                    text(selected, "timeSpan"));
        } catch (NumberFormatException ex) {
            throw new IllegalStateException("未来降雨源unitType不是整数：" + unitType);
        }
    }

    private Element findScheme(Document document, String targetSchemeTimeType) {
        for (Element scheme : directChildren(document.getDocumentElement(), "scheme")) {
            if (targetSchemeTimeType.equals(text(scheme, "timeType"))) return scheme;
        }
        throw new IllegalStateException("HFSchemeConf.xml中没有" + targetSchemeTimeType + "方案");
    }

    private Document parse(String path, String label) {
        try {
            File file = new File(path);
            if (!file.isAbsolute()) file = new File(System.getProperty("user.dir"), path);
            if (!file.isFile()) throw new IllegalStateException(label + "文件不存在：" + file.getPath());
            return secureFactory().newDocumentBuilder().parse(file);
        } catch (IllegalStateException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException(label + "读取失败：" + ex.getMessage(), ex);
        }
    }

    private DocumentBuilderFactory secureFactory() throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance(
                "com.sun.org.apache.xerces.internal.jaxp.DocumentBuilderFactoryImpl",
                AgentRainfallConfiguration.class.getClassLoader());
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

    private List<Element> regions(Element parent) {
        return descendants(parent, "region");
    }

    private List<Element> descendants(Element parent, String name) {
        List<Element> result = new ArrayList<Element>();
        NodeList nodes = parent.getElementsByTagName(name);
        for (int i = 0; i < nodes.getLength(); i++) result.add((Element) nodes.item(i));
        return result;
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

    private Element findByChildText(List<Element> elements, String childName, String value) {
        if (value == null) return null;
        for (Element element : elements) if (value.equals(text(element, childName))) return element;
        return null;
    }

    private List<String> childTexts(List<Element> elements, String childName) {
        List<String> values = new ArrayList<String>();
        for (Element element : elements) values.add(text(element, childName));
        return values;
    }

    private String text(Element parent, String childName) {
        for (Element element : directChildren(parent, childName)) {
            return element.getTextContent() == null ? "" : element.getTextContent().trim();
        }
        return "";
    }

    private String joinNames(List<Element> elements, String childName) {
        List<String> names = new ArrayList<String>();
        for (Element element : elements) {
            String name = text(element, childName);
            if (!name.isEmpty() && !names.contains(name)) names.add(name);
        }
        return join(names);
    }

    private String availableRegionNames(List<Element> basins) {
        Set<String> names = new LinkedHashSet<String>();
        for (Element basin : basins) {
            for (Element region : regions(basin)) names.add(text(region, "regionName"));
        }
        return join(new ArrayList<String>(names));
    }

    private String join(List<String> values) {
        StringBuilder result = new StringBuilder();
        for (String value : values) {
            if (result.length() > 0) result.append('、');
            result.append(value);
        }
        return result.toString();
    }

    private String requireText(String value, String message) {
        if (value == null || value.trim().isEmpty()) throw new IllegalArgumentException(message);
        return value.trim();
    }

    private enum ScopeType {
        BASIN("流域面雨量"), REGION("区间面雨量");
        private final String label;
        ScopeType(String label) { this.label = label; }
        private static ScopeType resolve(String value) {
            if (value == null || value.trim().isEmpty()) {
                throw new IllegalArgumentException("type（面雨量类型）不能为空");
            }
            String normalized = value.trim().replace("未来", "").replace("预报", "");
            if (normalized.contains("流域") && normalized.contains("雨量")) return BASIN;
            if ((normalized.contains("区间") || "面雨量".equals(normalized))
                    && normalized.contains("雨量")) return REGION;
            throw new IllegalArgumentException("type只支持流域面雨量或区间面雨量");
        }

        private static boolean isGenericRainfall(String value) {
            if (value == null) return false;
            String normalized = value.trim().replace("未来", "").replace("预报", "");
            return "面雨量".equals(normalized);
        }
    }

    public static final class RainSource {
        private final String name;
        private final int subtype;
        private final String timeSpan;
        private RainSource(String name, int subtype, String timeSpan) {
            this.name = name;
            this.subtype = subtype;
            this.timeSpan = timeSpan;
        }
        public String getName() { return name; }
        public int getSubtype() { return subtype; }
        public String getTimeSpan() { return timeSpan; }
    }

    public static final class Target {
        private final String type;
        private final String name;
        private final String basinName;
        private final String objectId;
        private final String basinId;

        private Target(String type, String name, String basinName,
                       String objectId, String basinId) {
            this.type = type;
            this.name = name;
            this.basinName = basinName;
            this.objectId = objectId;
            this.basinId = basinId;
        }

        public String getType() { return type; }
        public String getName() { return name; }
        public String getBasinName() { return basinName; }
        public String getObjectId() { return objectId; }
        public String getBasinId() { return basinId; }
        public boolean isBasin() { return ScopeType.BASIN.label.equals(type); }
    }
}
