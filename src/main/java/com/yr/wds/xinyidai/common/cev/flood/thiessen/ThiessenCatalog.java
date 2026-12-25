package com.yr.wds.xinyidai.common.cev.flood.thiessen;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.locationtech.jts.geom.*;
import org.locationtech.jts.io.geojson.GeoJsonReader;
import org.springframework.util.DigestUtils;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

final class ThiessenCatalog {
    static final class Feature {
        public final String id;
        public final String name;
        public final Double lon;
        public final Double lat;
        final Geometry geometry;
        final boolean coordinateMismatch;

        Feature(JsonNode properties, Geometry geometry) {
            this.id = properties.path("id").asText("").trim();
            this.name = properties.path("name").asText(id);
            this.geometry = geometry;
            boolean point = geometry instanceof Point;
            lon = point ? geometry.getCoordinate().x : null;
            lat = point ? geometry.getCoordinate().y : null;
            coordinateMismatch = point && (mismatch(properties.get("lon"), lon)
                    || mismatch(properties.get("lat"), lat));
        }

        private static boolean mismatch(JsonNode property, double actual) {
            return property != null && !(Math.abs(property.asDouble(Double.NaN) - actual) <= 1e-8);
        }
    }

    Feature basin;
    final Map<String, Feature> regions = new LinkedHashMap<>();
    final Map<String, Set<String>> basinStations = new HashMap<>();
    final Map<String, Feature> stations = new LinkedHashMap<>();
    private final String defaultType;
    final Map<String, Set<String>> defaults = new LinkedHashMap<>();
    final Map<String, Map<String, Double>> referenceWeights = new HashMap<>();
    final Map<String, String> areaPoints = new HashMap<>();
    final Map<String, String> stationPoints = new HashMap<>();
    final Map<String, List<Integer>> steps = new LinkedHashMap<>();
    final String mapVersion;
    final String associationVersion;

    ThiessenCatalog(ObjectMapper mapper, Path map, Path scheme, Path window, String timeType) throws Exception {
        byte[] json = Files.readAllBytes(map);
        mapVersion = DigestUtils.md5DigestAsHex(json);
        GeoJsonReader reader = new GeoJsonReader();
        try (JsonParser parser = mapper.getFactory().createParser(json)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) throw new IllegalArgumentException("地图格式错误");
            while (parser.nextToken() == JsonToken.FIELD_NAME) {
                String field = parser.getCurrentName();
                parser.nextToken();
                if (!"features".equals(field)) {
                    parser.skipChildren();
                    continue;
                }
                if (!parser.isExpectedStartArrayToken()) throw new IllegalArgumentException("地图缺少要素数组");
                while (parser.nextToken() == JsonToken.START_OBJECT) {
                    JsonNode feature = mapper.readTree(parser);
                    JsonNode properties = feature.path("properties");
                    String type = properties.path("element").asText();
                    boolean region = "region".equals(type);
                    boolean isBasin = "basin".equals(type);
                    if (!region && !isBasin && !"rain_station".equals(type)) continue;
                    Geometry geometry = reader.read(feature.path("geometry").toString());
                    String id = properties.path("id").asText("").trim();
                    if (id.isEmpty() || geometry.isEmpty()
                            || !((region || isBasin) ? geometry instanceof Polygonal : geometry instanceof Point)) {
                        throw new IllegalArgumentException("要素编号或几何类型错误：" + id);
                    }
                    for (Coordinate c : geometry.getCoordinates()) {
                        if (!(Math.abs(c.x) <= 180 && Math.abs(c.y) <= 90)) {
                            throw new IllegalArgumentException("非法经纬度：" + id);
                        }
                    }
                    if (isBasin) {
                        if (basin != null) throw new IllegalArgumentException("地图包含多个流域边界");
                        basin = new Feature(properties, geometry);
                        continue;
                    }
                    Map<String, Feature> index = region ? regions : stations;
                    if (index.put(id, new Feature(properties, geometry)) != null) {
                        throw new IllegalArgumentException("地图要素编号重复：" + id);
                    }
                }
                if (parser.currentToken() != JsonToken.END_ARRAY) throw new IllegalArgumentException("地图要素格式错误");
            }
        }
        if (regions.isEmpty() || stations.isEmpty()) throw new IllegalArgumentException("缺少区域或雨量站");
        byte[] xml = Files.readAllBytes(scheme);

        // 工程内旧版 Xerces 缺少 setFeature，限定此处使用 JDK 8 自带的解析器。
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance(
                "com.sun.org.apache.xerces.internal.jaxp.DocumentBuilderFactoryImpl", null);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setExpandEntityReferences(false);
        NodeList ranges = factory.newDocumentBuilder().parse(window.toFile()).getElementsByTagName("RainShowTimeStep");
        for (int i = 0; i < ranges.getLength(); i++) {
            Element range = (Element) ranges.item(i);
            String type = value(range, "timeType");
            if (!"RSHour".equals(type) && !"RSDay".equals(type)) continue;
            List<Integer> allowed = new ArrayList<>();
            for (String step : value(range, "steps").split(",")) {
                int span = Integer.parseInt(step.trim());
                if (span > 0 && span <= 366) allowed.add(span);
            }
            steps.put("RSHour".equals(type) ? "hour" : "day", allowed);
        }
        Element root = factory.newDocumentBuilder().parse(new ByteArrayInputStream(xml)).getDocumentElement();
        // 实况全流域按方案配置取站，不按某一时次是否有雨量过滤。
        for (Element selected : children(root, "scheme")) {
            String type = value(selected, "timeType");
            if (!"RSDay".equals(type) && !"RSHour".equals(type)) continue;
            Set<String> ids = basinStations.computeIfAbsent("RSDay".equals(type) ? "day" : "hour",
                    key -> new LinkedHashSet<>());
            NodeList units = selected.getElementsByTagName("unit");
            for (int i = 0; i < units.getLength(); i++) {
                Element unit = (Element) units.item(i);
                if (!Boolean.parseBoolean(value(unit, "valid"))) continue;
                for (Element station : children(unit, "preStation")) {
                    String id = value(station, "preStaSenid");
                    if (Boolean.parseBoolean(value(station, "isValid")) && stations.containsKey(id)) ids.add(id);
                }
            }
        }
        for (Element selected : children(root, "scheme")) {
            String schemeType = value(selected, "timeType");
            if ("RSHour".equals(schemeType) || "RSDay".equals(schemeType)) {
                String prefix = "RSHour".equals(schemeType) ? "hour/" : "day/";
                NodeList regionsInScheme = selected.getElementsByTagName("region");
                for (int i = 0; i < regionsInScheme.getLength(); i++) {
                    Element region = (Element) regionsInScheme.item(i);
                    String key = prefix + value(region, "regionId");
                    referenceWeights.merge(key, singleUnitWeights(region), (a, b) -> Collections.emptyMap());
                }
            }
        }
        if (basinStations.isEmpty()) throw new IllegalArgumentException("找不到日或小时预报方案");
        String preferred = "RSDay".equals(timeType) ? "day" : "hour";
        defaultType = basinStations.containsKey(preferred) ? preferred : basinStations.keySet().iterator().next();
        associationVersion = defaultType + "-" + DigestUtils.md5DigestAsHex(xml);
        for (Element selected : children(root, "scheme")) {
            String step = value(selected, "timeType");
            if (!"RSDay".equals(step) && !"RSHour".equals(step)) continue;
            String type = "RSDay".equals(step) ? "day" : "hour";
            NodeList gauges = selected.getElementsByTagName("preStation");
            for (int i = 0; i < gauges.getLength(); i++) {
                Element gauge = (Element) gauges.item(i);
                String point = value(gauge, "preStaId");
                if (type.equals(defaultType) && point.matches("[0-9]+")) stationPoints.put(value(gauge, "preStaSenid"), point);
            }
            NodeList nodes = selected.getElementsByTagName("region");
            for (int i = 0; i < nodes.getLength(); i++) {
                Element region = (Element) nodes.item(i);
                String id = value(region, "regionId");
                if (!regions.containsKey(id)) continue;
                Element section = (Element) region.getParentNode();
                String sectionId = value(section, "interSecId");
                if (sectionId.isEmpty()) sectionId = value(section, "outSecId");
                if (type.equals(defaultType) && sectionId.matches("[0-9]+")) {
                    areaPoints.put(id, Long.toString(Math.addExact(Long.parseLong(sectionId), 5000L)));
                }
                Set<String> ids = defaults.computeIfAbsent(type + "/" + id, key -> new LinkedHashSet<>());
                for (Element unit : children(region, "unit")) {
                    if (!Boolean.parseBoolean(value(unit, "valid"))) continue;
                    for (Element station : children(unit, "preStation")) {
                        if (Boolean.parseBoolean(value(station, "isValid"))) {
                            ids.add(value(station, "preStaSenid"));
                        }
                    }
                }
            }
        }
    }

    Set<String> defaultStations(String type, String regionId) {
        String step = type != null && basinStations.containsKey(type) ? type : defaultType;
        return defaults.getOrDefault(step + "/" + regionId, Collections.emptySet());
    }

    // 只有一个有效单元，且原配置自身闭合时，才有无歧义的区域参考权重。
    private static Map<String, Double> singleUnitWeights(Element region) {
        Map<String, Double> weights = new LinkedHashMap<>();
        int active = 0;
        for (Element unit : children(region, "unit")) {
            if (!Boolean.parseBoolean(value(unit, "valid"))) continue;
            if (++active > 1) return Collections.emptyMap();
            for (Element station : children(unit, "preStation")) {
                if (!Boolean.parseBoolean(value(station, "isValid"))) continue;
                String id = value(station, "preStaSenid");
                double w;
                try { w = Double.parseDouble(value(station, "preStaWeight")); }
                catch (NumberFormatException e) { return Collections.emptyMap(); }
                if (id.isEmpty() || !(w >= 0 && w <= 1)) return Collections.emptyMap();
                if (w > 0) weights.merge(id, w, Double::sum);
            }
        }
        double total = weights.values().stream().mapToDouble(Double::doubleValue).sum();
        return Math.abs(total - 1) <= 1e-8 ? weights : Collections.emptyMap();
    }

    private static List<Element> children(Element parent, String tag) {
        List<Element> result = new ArrayList<>();
        NodeList nodes = parent.getChildNodes();
        for (int i = 0; i < nodes.getLength(); i++) {
            if (tag.equals(nodes.item(i).getNodeName())) result.add((Element) nodes.item(i));
        }
        return result;
    }

    private static String value(Element parent, String tag) {
        List<Element> matches = children(parent, tag);
        return matches.isEmpty() ? "" : matches.get(0).getTextContent().trim();
    }
}
