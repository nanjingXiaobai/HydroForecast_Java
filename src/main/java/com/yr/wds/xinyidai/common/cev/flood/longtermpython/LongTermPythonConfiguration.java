package com.yr.wds.xinyidai.common.cev.flood.longtermpython;

import org.springframework.stereotype.Component;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;

/** Optional, site-local configuration. Missing XML disables only this module. */
@Component
public class LongTermPythonConfiguration {
    // This module belongs to the Java backend. Never load the Python bundle's copy.
    private final Path path = Paths.get(System.getProperty("user.dir"), "conf", "longtermpython", "stations.xml");

    public boolean enabled() { return path.toFile().isFile(); }

    public Settings load() {
        if (!enabled()) return null;
        try {
            // The vendor jar bundles an obsolete JAXP provider whose setFeature method is missing.
            // Select the JDK provider explicitly so secure XML parsing also works in the packaged app.
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance(
                    "com.sun.org.apache.xerces.internal.jaxp.DocumentBuilderFactoryImpl", null);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            Document document = factory.newDocumentBuilder().parse(path.toFile());
            Element root = document.getDocumentElement();
            if (!"longTermPython".equals(root.getTagName())) throw new IllegalArgumentException("XML根节点必须为longTermPython");
            List<Station> stations = new ArrayList<Station>();
            NodeList nodes = root.getElementsByTagName("station");
            for (int i = 0; i < nodes.getLength(); i++) {
                Element element = (Element) nodes.item(i);
                if ("false".equalsIgnoreCase(text(element, "enabled", "true"))) continue;
                Station station = new Station(required(element, "id"), required(element, "name"),
                        required(element, "inflowSenid"), element.getAttribute("rainfallSenid"),
                        Boolean.parseBoolean(text(element, "rainfallTest", "false")),
                        required(element, "database"),
                        required(element, "featureCols"),
                        Double.parseDouble(text(element, "informerWeight", "0.45")));
                if (station.informerWeight < 0 || station.informerWeight > 1) throw new IllegalArgumentException("informerWeight必须在0到1之间");
                station.monthTable = text(element, "monthTable", "MONTHDB");
                if (!station.monthTable.matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)?"))
                    throw new IllegalArgumentException("monthTable必须为表名或模式.表名");
                station.historyStart = text(element, "historyStart", "");
                if (!station.historyStart.isEmpty()) java.time.YearMonth.parse(station.historyStart);
                for (Station previous : stations) if (previous.id.equals(station.id)) throw new IllegalArgumentException("重复电站ID: " + station.id);
                stations.add(station);
            }
            Map<String, String> names = new LinkedHashMap<>();
            Map<String, FactorScore> scores = new LinkedHashMap<>();
            NodeList factors = root.getElementsByTagName("factor");
            for (int i = 0; i < factors.getLength(); i++) {
                Element factor = (Element) factors.item(i);
                String code = required(factor, "code");
                names.put(code, required(factor, "name"));
                String stationId = factor.getAttribute("stationId").trim();
                String scoreKey = stationId.isEmpty() ? code : stationId + ":" + code;
                if (scores.containsKey(scoreKey)) throw new IllegalArgumentException("重复气象因子评分: " + scoreKey);
                scores.put(scoreKey, new FactorScore(Double.parseDouble(required(factor, "combinedScore")),
                        Double.parseDouble(required(factor, "pearsonAbsolute")),
                        Integer.parseInt(required(factor, "bestLagMonths"))));
            }
            return new Settings(text(root, "pythonServiceUrl", "http://127.0.0.1:8099"),
                    Collections.unmodifiableList(stations), names, scores);
        } catch (Exception ex) {
            throw new IllegalStateException("Python中长期预报配置解析失败: " + path + ": " + ex.getMessage(), ex);
        }
    }

    private static String required(Element element, String name) {
        String value = element.getAttribute(name).trim();
        if (value.isEmpty()) throw new IllegalArgumentException(element.getTagName() + "缺少" + name);
        return value;
    }
    private static String text(Element element, String name, String defaultValue) {
        String value = element.getAttribute(name).trim();
        return value.isEmpty() ? defaultValue : value;
    }
    public static final class Settings {
        public final String pythonServiceUrl;
        public final List<Station> stations;
        public final Map<String, String> factorNames;
        public final Map<String, FactorScore> factorScores;
        Settings(String pythonServiceUrl, List<Station> stations,
                 Map<String, String> factorNames, Map<String, FactorScore> factorScores) {
            this.pythonServiceUrl = pythonServiceUrl;
            this.stations = stations;
            this.factorNames = Collections.unmodifiableMap(factorNames);
            this.factorScores = Collections.unmodifiableMap(factorScores);
        }
        public Station station(String id) {
            for (Station station : stations) if (station.id.equals(id)) return station;
            throw new IllegalArgumentException("未配置电站: " + id);
        }
    }
    public static final class FactorScore {
        public final double combinedScore, pearsonAbsolute;
        public final int bestLagMonths;
        FactorScore(double combinedScore, double pearsonAbsolute, int bestLagMonths) {
            if (!Double.isFinite(combinedScore) || !Double.isFinite(pearsonAbsolute) || bestLagMonths < 0)
                throw new IllegalArgumentException("气象因子评分无效");
            this.combinedScore = combinedScore;
            this.pearsonAbsolute = pearsonAbsolute;
            this.bestLagMonths = bestLagMonths;
        }
    }
    public static final class Station {
        public final String id, name, inflowSenid, rainfallSenid, database;
        public final List<String> featureCols;
        public final double informerWeight;
        public final boolean rainfallTest;
        public String monthTable = "MONTHDB";
        // New weights refit the scaler on training history; explicit start prevents silent truncation.
        public String historyStart = "";
        Station(String id, String name, String inflowSenid, String rainfallSenid, boolean rainfallTest, String database,
                String featureCols, double informerWeight) {
            this.id = id; this.name = name; this.inflowSenid = inflowSenid;
            this.rainfallSenid = rainfallSenid; this.database = database;
            this.rainfallTest = rainfallTest;
            if ("TO_BE_CONFIRMED".equals(database))
                throw new IllegalArgumentException(id + "的database服务标识尚未确认");
            this.informerWeight = informerWeight;
            List<String> columns = new ArrayList<String>();
            for (String column : featureCols.split(",")) columns.add(column.trim());
            if (columns.isEmpty() || !"inflow".equals(columns.get(0)) || columns.contains(""))
                throw new IllegalArgumentException(id + "的featureCols必须以inflow开头且不能为空");
            if (columns.size() != new java.util.HashSet<String>(columns).size())
                throw new IllegalArgumentException(id + "的featureCols存在重复字段");
            for (int i = 1; i < columns.size(); i++)
                if (!columns.get(i).matches("[A-Z][0-9]+"))
                    throw new IllegalArgumentException(id + "的气候因子列名无效: " + columns.get(i));
            this.featureCols = Collections.unmodifiableList(columns);
        }
    }
}
