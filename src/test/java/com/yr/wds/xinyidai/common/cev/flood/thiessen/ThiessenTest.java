package com.yr.wds.xinyidai.common.cev.flood.thiessen;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.nio.charset.StandardCharsets;
import org.springframework.mock.web.MockHttpServletRequest;
import org.locationtech.jts.geom.*;
import org.locationtech.jts.io.WKTReader;
import org.springframework.web.server.ResponseStatusException;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ThiessenTest {
    // 现场文件只在本地验收时传入，不随应用包发布。
    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "thiessen.lishui", matches = ".+")
    void lishuiDailySite() throws Exception {
        Path root = Paths.get(System.getProperty("thiessen.lishui"));
        String id = "LiShui";
        ThiessenController api = new ThiessenController(new ObjectMapper(), ThiessenMapAvailable.discover(root),
                root.resolve("HFSchemeConf.xml").toString(), "RSHour", root.resolve("HFWindowConf.xml").toString());
        assertTrue(api.maps().contains(id));
        assertThrows(ResponseStatusException.class, () -> api.regions("../LiShui", null));
        JsonNode regions = api.regions(id, null);
        assertEquals(24, regions.get("regions").size());
        JsonNode day = api.layer(id, "day");
        assertEquals("map", day.path("selectionSource").asText());
        assertEquals(270, day.path("features").size());
        Set<String> matched = new HashSet<>(), assigned = new HashSet<>();
        int counts = 0;
        for (JsonNode region : regions.get("regions")) {
            ThiessenController.PreviewRequest req = new ThiessenController.PreviewRequest();
            req.mapId = id;
            req.regionId = region.get("id").asText();
            req.mapVersion = regions.get("mapVersion").asText();
            JsonNode data = api.stationList(req.regionId, id, req.mapVersion, "day");
            assertEquals("geometry", data.path("selectionSource").asText());
            assertEquals(270, data.get("candidates").size());
            assertTrue(matched.add(data.get("schemeRegionId").asText()));
            assertFalse(data.get("schemeRegionId").isNull());
            assertEquals(0, data.path("referenceWeights").size());
            assertEquals(0, data.path("unmatchedStationIds").size());
            if ("17500001".equals(req.regionId)) {
                assertEquals("1701", data.get("schemeRegionId").asText());
                assertEquals(7, data.get("stationIds").size());
            }
            data.get("stationIds").forEach(s -> assigned.add(s.asText()));
            req.associationVersion = data.get("associationVersion").asText();
            req.stationIds = new ArrayList<>();
            data.get("stationIds").forEach(s -> req.stationIds.add(s.asText()));
            for (JsonNode candidate : data.get("candidates")) {
                assertEquals(candidate.get("insideRegion").asBoolean(), req.stationIds.contains(candidate.get("id").asText()));
            }
            if (req.stationIds.isEmpty()) continue;
            JsonNode result = api.preview(req, new MockHttpServletRequest());
            assertEquals(1, result.get("weightSum").asDouble(), 1e-8);
            counts++;
        }
        System.out.println("LiShui calculated regions=" + counts);
        assertEquals(242, assigned.size());
        assertEquals(22, counts);
    }

    @Test
    void onlyForecastMapEnablesThiessen(@TempDir Path root) throws Exception {
        Path map = root.resolve(ThiessenMapAvailable.DIRECTORY).resolve("AnotherSite.json");
        Path old = root.resolve("BOOT-INF/classes/static/json/mapJson/wujiangChongqing.json");
        Files.createDirectories(old.getParent());
        Files.createFile(old);
        assertFalse(ThiessenMapAvailable.readable(map));
        Files.createDirectories(map.getParent());
        Files.copy(Paths.get("src/test/resources/thiessen/wujiangChongqing.json"), map);
        assertTrue(ThiessenMapAvailable.readable(map));
        Files.write(map.resolveSibling("stationForecastProcess.json"), "{}".getBytes(StandardCharsets.UTF_8));
        assertEquals(Collections.singletonMap("AnotherSite", map), ThiessenMapAvailable.discover(map.getParent()));
        ThiessenController api = new ThiessenController(new ObjectMapper(), map.toString(),
                "src/test/resources/thiessen/HFSchemeConf.xml", "wujiangChongqing", "RSHour",
                "src/test/resources/thiessen/HFWindowConf.xml");
        assertTrue(api.regions("wujiangChongqing", null).get("regions").size() > 0);
        Files.move(map.getParent(), root.resolve("offline"));
        ResponseStatusException failure = assertThrows(ResponseStatusException.class,
                () -> api.regions("wujiangChongqing", null));
        assertEquals(404, failure.getStatus().value());
    }

    @Test
    void rainfallTimeAndStationMapping() throws Exception {
        Path files = Paths.get("src/test/resources/thiessen");
        ThiessenCatalog catalog = new ThiessenCatalog(new ObjectMapper(), files.resolve("wujiangChongqing.json"),
                files.resolve("HFSchemeConf.xml"), files.resolve("HFWindowConf.xml"), "RSHour");
        assertEquals("216001", catalog.areaPoints.get("21100101"));
        assertEquals(10, catalog.areaPoints.size());
        assertEquals("1443059246915840", catalog.stationPoints.get("1443059246915840.M12000"));
        assertEquals(Arrays.asList(1, 3, 6, 12, 24), catalog.steps.get("hour"));
        Map<String, String> ids = new HashMap<>();
        ids.put("area", "216001");
        ids.put("station", "1443059246915840");
        Map<String, List<Map<String, Object>>> data = new HashMap<>();
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            Map<String, Object> row = new HashMap<>();
            row.put("time", "2026-12-11T0" + i + ":00:00.000+08:00");
            row.put("v", i);
            rows.add(row);
        }
        data.put("216001", rows);
        data.put("1443059246915840", Arrays.asList(rows.get(0), rows.get(2)));
        LocalDateTime start = LocalDateTime.of(2026, 12, 11, 0, 0);
        Map<String, Double> totals = RainfallComparison.aggregate(ids, data, start, 3, ChronoUnit.HOURS);
        assertEquals(3.0, totals.get("area"), 1e-9);
        assertFalse(totals.containsKey("station"));
        assertEquals(0.0, RainfallComparison.aggregate(ids, data, start, 1, ChronoUnit.HOURS).get("station"), 1e-9);
    }

    @Test
    void wujiangWeightsKeepMeasuredRegionSeparate() throws Exception {
        Path files = Paths.get("src/test/resources/thiessen");
        ThiessenCatalog catalog = new ThiessenCatalog(new ObjectMapper(), files.resolve("wujiangChongqing.json"),
                files.resolve("HFSchemeConf.xml"), files.resolve("HFWindowConf.xml"), "RSHour");
        Map<String, Double> weights = catalog.referenceWeights.get("hour/21100101");
        assertEquals(5, weights.size());
        assertTrue(catalog.referenceWeights.get("hour/11900101").isEmpty());
        Map<String, Double> mm = new HashMap<>();
        mm.put("1443059169345792.M12000", 6.5);
        mm.put("1443059239862528.M12000", 0.5);
        mm.put("1443059243581696.M12000", 0.5);
        mm.put("1443059246915840.M12000", 28.0);
        mm.put("1443059262628096.M12000", 3.0);
        assertEquals(7.69, RainfallComparison.configuredRainfall(weights, mm), 1e-8);
        JsonNode preview = new ThiessenPreview(new ObjectMapper(), new ThiessenOptions())
                .calculate(catalog, "21100101", new ArrayList<>(weights.keySet()));
        JsonNode result = RainfallComparison.compare(preview.get("stations"), mm);
        assertTrue(result.get("regionRainfall").isNull());
        assertEquals(0, result.get("missingStations").size());
        mm.remove("1443059246915840.M12000");
        assertNull(RainfallComparison.configuredRainfall(weights, mm));
    }

    @Test
    void wujiangBindsNumericHourlyPointsAndFullDailyStation() throws Exception {
        java.sql.Connection db = org.mockito.Mockito.mock(java.sql.Connection.class);
        java.sql.PreparedStatement ps = org.mockito.Mockito.mock(java.sql.PreparedStatement.class);
        org.mockito.Mockito.when(db.prepareStatement(org.mockito.ArgumentMatchers.anyString())).thenReturn(ps);
        org.mockito.Mockito.when(ps.executeQuery()).thenReturn(org.mockito.Mockito.mock(java.sql.ResultSet.class));
        LocalDateTime time = LocalDateTime.of(2025, 9, 12, 18, 0);
        WujiangRainReader.readRows(db, new HashMap<>(), Arrays.asList("1443059246915840", "216001"),
                time, time, true);
        org.mockito.Mockito.verify(db).prepareStatement(org.mockito.ArgumentMatchers.startsWith(
                "SELECT SENID, TIME, V FROM HOURDB WHERE SENID IN (?,?)"));
        org.mockito.Mockito.verify(ps).setLong(1, 1443059246915840L);
        org.mockito.Mockito.verify(ps).setLong(2, 216001L);
        WujiangRainReader.readRows(db, new HashMap<>(), Collections.singletonList("1443059246915840.M12000"),
                time, time, false);
        org.mockito.Mockito.verify(db).prepareStatement(org.mockito.ArgumentMatchers.startsWith(
                "SELECT SENID, TIME, V FROM DAYDB WHERE SENID IN (?)"));
        org.mockito.Mockito.verify(ps).setString(1, "1443059246915840.M12000");
    }

    @Test
    void stationLookupKeepsMapIdentityAndUsesConfiguredNumericPoint() throws Exception {
        Path files = Paths.get("src/test/resources/thiessen");
        ThiessenCatalog catalog = new ThiessenCatalog(new ObjectMapper(), files.resolve("wujiangChongqing.json"),
                files.resolve("HFSchemeConf.xml"), files.resolve("HFWindowConf.xml"), "RSHour");
        String id = "123.M12000";
        assertEquals("123", RainfallComparison.stationPoint(catalog, id, false));
        catalog.stationPoints.put(id, "456");
        assertEquals("456", RainfallComparison.stationPoint(catalog, id, false));
        assertEquals(id, RainfallComparison.stationPoint(catalog, id, true));
        assertNull(RainfallComparison.stationPoint(catalog, "unknown", false));
    }

    private final GeometryFactory factory = new GeometryFactory();
    private final Geometry square = factory.toGeometry(new Envelope(0, 10, 0, 10));

    private VoronoiEngine.Partition partition(double... xs) {
        Map<String, Coordinate> sites = new LinkedHashMap<>();
        for (int i = 0; i < xs.length; i++) sites.put("S" + i, new Coordinate(xs[i], 5));
        return VoronoiEngine.calculate(square, sites);
    }

    @Test
    void singleTwoCollinearAndExternal() {
        assertEquals(100, partition(-5).cells.get("S0").getArea(), 1e-9);
        assertEquals(50, partition(2, 8).cells.get("S0").getArea(), 1e-9);
        assertEquals(20, partition(-2, 6).cells.get("S0").getArea(), 1e-9);
        assertTrue(partition(5, 100).cells.get("S1").isEmpty());
        assertEquals(20, partition(0, 4, 8).cells.get("S0").getArea(), 1e-9);
        assertEquals(40, partition(8, 0, 4).cells.get("S2").getArea(), 1e-9);
        assertThrows(IllegalArgumentException.class, () -> partition(5, 5));
        assertThrows(IllegalArgumentException.class, () -> partition());
    }

    @Test
    void holesAndIslands() throws Exception {
        Geometry region = new WKTReader().read("MULTIPOLYGON (((0 0,10 0,10 10,0 10,0 0),"
                + "(2 2,2 4,4 4,4 2,2 2)),((12 0,14 0,14 2,12 2,12 0)))");
        Geometry holed = region.getGeometryN(0);
        Map<String, Coordinate> one = Collections.singletonMap("only", new Coordinate(1, 1));
        assertEquals(96, VoronoiEngine.calculate(holed, one).cells.get("only").getArea(), 1e-9);
        assertEquals(2, VoronoiEngine.calculate(region, one).cells.get("only").getNumGeometries());
        Map<String, Coordinate> sites = new LinkedHashMap<>();
        sites.put("east", new Coordinate(13, 1));
        sites.put("north", new Coordinate(1, 8));
        sites.put("west", new Coordinate(1, 1));
        VoronoiEngine.Partition result = VoronoiEngine.calculate(region, sites);
        assertEquals("THIESSEN_JTS", result.algorithm);
        assertEquals(100, result.cells.values().stream().mapToDouble(Geometry::getArea).sum(), 1e-7);
        sites.forEach((id, point) -> assertTrue(result.cells.get(id).covers(factory.createPoint(point))));
    }

    @Test
    void projectionRoundTrip() {
        LocalProjection projection = new LocalProjection(new Coordinate(108.35972288, 30.13208485));
        Point station = factory.createPoint(new Coordinate(108.51, 30.01));
        assertEquals(0, projection.geographic(projection.project(station)).distance(station), 1e-8);
    }

    @Test
    void httpPreviewAndStationSelection(@TempDir Path directory) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        Path map = directory.resolve("test.json");
        Path scheme = directory.resolve("scheme.xml");
        String data = "{'type':'FeatureCollection','features':["
                + "{'type':'Feature','properties':{'element':'region','id':1},'geometry':{'type':'Polygon',"
                + "'coordinates':[[[108,30],[109,30],[109,31],[108,31],[108,30]]]}},"
                + "{'type':'Feature','properties':{'element':'rain_station','id':'001.M12000'},"
                + "'geometry':{'type':'Point','coordinates':[108.5,30.5]}},"
                + "{'type':'Feature','properties':{'element':'rain_station','id':'outside'},"
                + "'geometry':{'type':'Point','coordinates':[116,31]}}]}";
        Files.write(map, data.replace((char) 39, (char) 34).getBytes(StandardCharsets.UTF_8));
        String unit = "<unit><valid>true</valid><preStation><preStaSenid>001.M12000</preStaSenid>"
                + "<isValid>true</isValid></preStation></unit>";
        String xml = "<foreSchemeSet><scheme><timeType>RSHour</timeType><region><regionId>1</regionId>"
                + unit + unit + "</region></scheme></foreSchemeSet>";
        Files.write(scheme, xml.getBytes(StandardCharsets.UTF_8));
        MockMvc http = MockMvcBuilders.standaloneSetup(new ThiessenController(mapper, map.toString(),
                scheme.toString(), "test", "RSHour", "src/test/resources/thiessen/HFWindowConf.xml")).build();
        String base = "/api/gis/thiessen";
        String regions = http.perform(get(base + "/regions").param("mapId", "test"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        String version = mapper.readTree(regions).get("mapVersion").asText();
        String stations = http.perform(get(base + "/regions/1/stations").param("mapId", "test")
                .param("mapVersion", version)).andExpect(status().isOk())
                .andExpect(jsonPath("$.stationIds.length()").value(1))
                .andExpect(jsonPath("$.stationIds[0]").value("001.M12000"))
                .andReturn().getResponse().getContentAsString();
        ThiessenController.PreviewRequest request = new ThiessenController.PreviewRequest();
        request.mapId = "test";
        request.regionId = "1";
        request.mapVersion = version;
        request.associationVersion = mapper.readTree(stations).get("associationVersion").asText();
        request.stationIds = Arrays.asList("001.M12000", "outside");
        http.perform(post(base + "/preview").contentType("application/json").content(mapper.writeValueAsBytes(request)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.stations[1].weight").value(0.0))
                .andExpect(jsonPath("$.geojson.features[1].geometry").doesNotExist())
                .andExpect(jsonPath("$.stations[0].weight").value(1.0));
        http.perform(post(base + "/save").contentType("application/json").content("{}")).andExpect(status().isNotFound());
        http.perform(get(base + "/regions/1/result").param("mapId", "test")).andExpect(status().isNotFound());
        http.perform(get(base + "/regions/1/stations").param("mapId", "test").param("mapVersion", version))
                .andExpect(jsonPath("$.stationIds.length()").value(1)).andExpect(jsonPath("$.saved").doesNotExist());
        request.stationIds = Arrays.asList("outside", "outside");
        http.perform(post(base + "/preview").contentType("application/json").content(mapper.writeValueAsBytes(request)))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("DUPLICATE_STATION_ID"))
                .andExpect(jsonPath("$.requestId").isNotEmpty());
        request.stationIds = Collections.singletonList("unknown");
        http.perform(post(base + "/preview").contentType("application/json").content(mapper.writeValueAsBytes(request)))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("STATION_NOT_FOUND"));
        request.mapVersion = "outdated";
        http.perform(post(base + "/preview").contentType("application/json").content(mapper.writeValueAsBytes(request)))
                .andExpect(status().isConflict());
    }

    @Test
    void tengzigouReference() throws Exception {
        MockHttpServletRequest http = new MockHttpServletRequest();
        ThiessenController controller = new ThiessenController(new ObjectMapper(), "src/test/resources/thiessen/wujiangChongqing.json",
                "src/test/resources/thiessen/HFSchemeConf.xml", "wujiangChongqing", "RSHour",
                "src/test/resources/thiessen/HFWindowConf.xml");
        ThiessenController.PreviewRequest request = new ThiessenController.PreviewRequest();
        request.mapId = "wujiangChongqing";
        request.regionId = "21100101";
        JsonNode regions = controller.regions(request.mapId, null);
        request.mapVersion = regions.get("mapVersion").asText();
        JsonNode stations = controller.stations(request.regionId, request.mapId, request.mapVersion);
        assertEquals("scheme", stations.path("selectionSource").asText());
        assertEquals(5, stations.get("stationIds").size());
        assertEquals(87, stations.get("candidates").size());
        assertEquals(5, stations.at("/referenceWeights/hour").size());
        assertTrue(stations.at("/referenceWeights/hour/1443059246915840.M12000").isNumber());
        assertEquals(0.20, stations.at("/referenceWeights/hour/1443059246915840.M12000").asDouble(), 1e-9);
        assertTrue(controller.stations("11900101", request.mapId, request.mapVersion)
                .at("/referenceWeights/hour").isMissingNode());
        request.associationVersion = stations.get("associationVersion").asText();
        request.stationIds = Arrays.asList("1443059246915840.M12000", "1443059169345792.M12000",
                "1443059262628096.M12000", "1443059236946176.M12000", "1443059243581696.M12000",
                "1443059239862528.M12000");
        JsonNode result = controller.preview(request, http);
        assertEquals(615.3226444348, result.get("regionAreaKm2").asDouble(), 0.006153);
        double[] expected = {0.1729790888, 0.1501275650, 0.2930216567, 0.0918163790, 0.1193510171, 0.1727042934};
        for (int i = 0; i < expected.length; i++) {
            JsonNode row = result.get("stations").get(i);
            assertEquals(request.stationIds.get(i), row.get("stationId").asText());
            assertEquals(expected[i], row.get("weight").asDouble(), 1e-5);
        }
        assertEquals(6, result.at("/geojson/features").size());
        Map<String, Double> totals = new HashMap<>();
        for (String id : request.stationIds) totals.put(id, 10.0);
        assertEquals(10, RainfallComparison.compare(result.get("stations"), totals).get("thiessenRainfall").asDouble(), 1e-8);
        totals.replaceAll((id, rain) -> 0.0);
        assertEquals(0, RainfallComparison.compare(result.get("stations"), totals).get("thiessenRainfall").asDouble(), 0.0);
        totals.remove(request.stationIds.get(0));
        totals.put(request.stationIds.get(1), 0.0);
        JsonNode incomplete = RainfallComparison.compare(result.get("stations"), totals);
        assertTrue(incomplete.get("thiessenRainfall").isNull());
        assertEquals(1, incomplete.get("missingStations").size());
        assertEquals(10, regions.get("regions").size());
        int repaired = 0;
        for (JsonNode region : regions.get("regions")) {
            request.regionId = region.get("id").asText();
            JsonNode configured = controller.stations(request.regionId, request.mapId, request.mapVersion);
            assertEquals(0, configured.get("unmatchedStationIds").size());
            request.stationIds = new ArrayList<>();
            configured.get("stationIds").forEach(id -> request.stationIds.add(id.asText()));
            JsonNode preview = controller.preview(request, http);
            assertEquals(1, preview.get("weightSum").asDouble(), 1e-8);
            assertEquals(request.stationIds.size(), preview.at("/geojson/features").size());
            if (preview.get("geometryRepaired").asBoolean()) repaired++;
        }
        assertEquals(5, repaired);
        JsonNode layer = controller.layer(request.mapId, "hour");
        assertEquals("basin", layer.path("scope").asText());
        assertEquals(83, layer.path("stationCount").asInt());
        Set<String> shown = new HashSet<>();
        double basinWeight = 0;
        for (JsonNode face : layer.path("features")) {
            assertTrue(face.hasNonNull("geometry"));
            assertFalse(face.path("properties").has("regionId"));
            assertTrue(shown.add(face.at("/properties/stationId").asText()));
            basinWeight += face.at("/properties/weight").asDouble();
        }
        assertEquals(83, shown.size());
        assertFalse(shown.contains("1443059236946176.M12000"));
        JsonNode daily = controller.layer(request.mapId, "day");
        assertEquals("day", daily.path("schemeType").asText());
        assertEquals(83, daily.path("features").size());
        assertThrows(IllegalArgumentException.class, () -> controller.layer(request.mapId, "other"));
        assertEquals(1.0, basinWeight, 1e-8);
        JsonNode defaults = controller.stations("21100101", request.mapId, request.mapVersion);
        assertEquals(stations.get("stationIds"), defaults.get("stationIds"));
        assertFalse(defaults.has("resultVersion"));
        assertFalse(defaults.has("saved"));
        assertFalse(result.has("canSave"));
        assertEquals(layer, controller.layer(request.mapId, "hour"));
        request.mapVersion = "obsolete";
        assertThrows(ResponseStatusException.class, () -> controller.preview(request, http));
    }

    @Test
    void sameStationInTwoRegionsHasIndependentWeight() {
        Map<String, Coordinate> sites = new LinkedHashMap<>();
        sites.put("west", new Coordinate(2, 5));
        sites.put("east", new Coordinate(8, 5));
        Geometry shifted = factory.toGeometry(new Envelope(2, 12, 0, 10));
        VoronoiEngine.Partition first = VoronoiEngine.calculate(square, sites);
        VoronoiEngine.Partition second = VoronoiEngine.calculate(shifted, sites);
        assertEquals(0.5, first.cells.get("west").getArea() / square.getArea(), 1e-8);
        assertEquals(0.3, second.cells.get("west").getArea() / shifted.getArea(), 1e-8);
    }

    @Test
    void degenerateInputsAndWholePartitionFallback() {
        Map<String, Coordinate> points = new LinkedHashMap<>();
        points.put("a", new Coordinate(1, 5));
        points.put("b", new Coordinate(5, 5.00001));
        points.put("c", new Coordinate(9, 5));
        assertEquals("HALF_PLANE", VoronoiEngine.calculate(square, points).algorithm);
        points.put("b", new Coordinate(5, 9));
        VoronoiEngine.Partition retry = VoronoiEngine.calculate(square, points, 0.01, (region, sites) -> {
            throw new TopologyException("forced");
        });
        assertEquals("HALF_PLANE_FALLBACK", retry.algorithm);
        assertEquals("TopologyException", retry.fallbackReason);
        assertEquals(1, retry.weightSum, 1e-8);
        retry.cells.remove("c");
        assertThrows(IllegalStateException.class, () -> retry.validate(square, points.keySet()));
        Geometry strip = factory.toGeometry(new Envelope(0, 10, 0, 0.000001));
        assertEquals(1, VoronoiEngine.calculate(strip, points).weightSum, 1e-8);
        points.put("c", new Coordinate(Double.NaN, 0));
        assertThrows(IllegalArgumentException.class, () -> VoronoiEngine.calculate(square, points));
    }

    @Test
    void staleAlgorithmAndSchemeCannotBeReused(@TempDir Path dir) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        Path files = Paths.get("src/test/resources/thiessen");
        Path scheme = Files.write(dir.resolve("scheme.xml"), Files.readAllBytes(files.resolve("HFSchemeConf.xml")));
        ThiessenController api = new ThiessenController(mapper, files.resolve("wujiangChongqing.json").toString(),
                scheme.toString(), "map", "RSHour", files.resolve("HFWindowConf.xml").toString());
        MockHttpServletRequest http = new MockHttpServletRequest();
        ThiessenController.PreviewRequest p = new ThiessenController.PreviewRequest();
        p.mapId = "map";
        p.regionId = "11900101";
        p.mapVersion = api.regions("map", null).get("mapVersion").asText();
        JsonNode catalog = api.stations(p.regionId, "map", p.mapVersion);
        p.associationVersion = catalog.get("associationVersion").asText();
        p.stationIds = new ArrayList<>();
        catalog.get("stationIds").forEach(id -> p.stationIds.add(id.asText()));
        JsonNode preview = api.preview(p, http);
        assertTrue(preview.has("repairedBoundary"));
        assertFalse(preview.at("/repairInfo/reason").asText().contains("NaN"));
        ThiessenOptions options = new ThiessenOptions();
        options.setNearMeters(100000);
        api.configure(options);
        JsonNode current = api.preview(p, http);
        assertTrue(current.path("warnings").toString().contains("过近"));
        Files.write(scheme, new byte[]{32}, java.nio.file.StandardOpenOption.APPEND);
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> api.preview(p, http)).getStatus().value());
        p.associationVersion = api.stations(p.regionId, "map", p.mapVersion).get("associationVersion").asText();
        options.maxVertices = 1;
        assertEquals(400, assertThrows(ResponseStatusException.class, () -> api.preview(p, http)).getStatus().value());
        api.close();
    }

    @Test
    void filterLimitsAndCompression() throws Exception {
        ThiessenOptions config = new ThiessenOptions();
        config.setMaxRequestBytes(10);
        ThiessenFilter filter = new ThiessenFilter(config);
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/preview");
        request.setContent(new byte[11]);
        org.springframework.mock.web.MockHttpServletResponse large = new org.springframework.mock.web.MockHttpServletResponse();
        filter.doFilter(request, large, (a, b) -> fail("oversized request"));
        assertEquals(413, large.getStatus());
        request = new MockHttpServletRequest("GET", "/stations");
        request.addHeader("Accept-Encoding", "gzip");
        org.springframework.mock.web.MockHttpServletResponse response = new org.springframework.mock.web.MockHttpServletResponse();
        filter.doFilter(request, response, (a, b) -> b.getOutputStream().write(new byte[4096]));
        assertEquals("gzip", response.getHeader("Content-Encoding"));
        assertNotNull(response.getHeader("X-Request-Id"));
        try (java.util.zip.GZIPInputStream in = new java.util.zip.GZIPInputStream(
                new java.io.ByteArrayInputStream(response.getContentAsByteArray()))) {
            assertEquals(4096, org.springframework.util.StreamUtils.copyToByteArray(in).length);
        }
    }
}
