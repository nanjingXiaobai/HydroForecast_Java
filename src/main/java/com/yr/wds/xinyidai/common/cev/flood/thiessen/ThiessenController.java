package com.yr.wds.xinyidai.common.cev.flood.thiessen;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import javax.servlet.http.HttpServletRequest;
import java.io.IOException;
import org.locationtech.jts.io.geojson.GeoJsonWriter;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.concurrent.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.beans.factory.annotation.Autowired;

@org.springframework.context.annotation.Conditional(ThiessenMapAvailable.class)
@EnableConfigurationProperties(ThiessenOptions.class)
@RestController
public class ThiessenController implements MapRainStations {
    @Override
    public Set<String> supplementaryIds(String mapId, String step) {
        ThiessenCatalog catalog = load(mapId, null);
        if (!catalog.basinStations.containsKey(step) || !catalog.basinStations.get(step).isEmpty()) {
            return Collections.emptySet();
        }
        return Collections.unmodifiableSet(catalog.stations.keySet());
    }

    private static final Logger LOG = LoggerFactory.getLogger(ThiessenController.class);
    private ThiessenOptions options = new ThiessenOptions();
    private ThreadPoolExecutor workers = pool(2);

    private static ThreadPoolExecutor pool(int size) {
        return new ThreadPoolExecutor(0, size, 60, TimeUnit.SECONDS, new SynchronousQueue<>(), task -> {
            Thread t = new Thread(task, "thiessen-preview");
            t.setDaemon(true);
            return t;
        });
    }

    @Autowired
    void configure(ThiessenOptions config) {
        workers.shutdown();
        options = config;
        workers = pool(options.concurrency);
    }

    @javax.annotation.PreDestroy
    void close() { workers.shutdownNow(); }

    @org.springframework.context.annotation.Bean
    static org.springframework.boot.web.servlet.FilterRegistrationBean<ThiessenFilter> thiessenHttp(ThiessenOptions options) {
        org.springframework.boot.web.servlet.FilterRegistrationBean<ThiessenFilter> bean =
                new org.springframework.boot.web.servlet.FilterRegistrationBean<>(new ThiessenFilter(options));
        bean.addUrlPatterns("/api/gis/thiessen/*", "/forecast/thiessen/*");
        return bean;
    }

    private boolean compatible(ObjectNode data, ThiessenCatalog catalog) {
        return catalog.mapVersion.equals(data.path("mapVersion").asText())
                && catalog.associationVersion.equals(data.path("associationVersion").asText())
                && ThiessenPreview.VERSION.equals(data.path("algorithmVersion").asText())
                && options.strategy().equals(data.path("strategy").asText());
    }

    private final ObjectMapper mapper;
    private final Map<String, Path> maps;
    private final Path scheme;
    private final Path window;
    private final String timeType;
    private ThiessenCatalog cached;
    private List<Object> loadedVersion;
    // 仅为旧雨量对比接口保留限时权重，不缓存图形，不写磁盘。
    private final Map<String, ObjectNode> previews = new LinkedHashMap<>();

    @Autowired
    public ThiessenController(ObjectMapper mapper,
            @Value("${thiessen.scheme-file:conf/forecast/HFSchemeConf.xml}") String schemeFile,
            @Value("${thiessen.time-type:RSHour}") String timeType,
            @Value("${thiessen.window-file:conf/forecast/HFWindowConf.xml}") String windowFile) {
        this(mapper, ThiessenMapAvailable.discover(ThiessenMapAvailable.DIRECTORY), schemeFile, timeType, windowFile);
    }

    ThiessenController(ObjectMapper mapper, String mapFile, String schemeFile, String mapId,
                       String timeType, String windowFile) {
        this(mapper, Collections.singletonMap(mapId, Paths.get(mapFile)), schemeFile, timeType, windowFile);
    }

    ThiessenController(ObjectMapper mapper, Map<String, Path> maps, String schemeFile, String timeType, String windowFile) {
        this.mapper = mapper;
        this.maps = new TreeMap<>(maps);
        this.scheme = Paths.get(schemeFile);
        this.window = Paths.get(windowFile);
        this.timeType = timeType;
    }

    @GetMapping({"/api/gis/thiessen/maps", "/forecast/thiessen/maps"})
    public Set<String> maps() {
        return Collections.unmodifiableSet(maps.keySet());
    }

    private List<Object> version(Path map) throws IOException {
        List<Object> version = new ArrayList<>();
        version.add(map);
        for (Path file : Arrays.asList(map, scheme, window)) {
            BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class);
            Collections.addAll(version, attrs.lastModifiedTime(), attrs.size(), attrs.fileKey());
        }
        return version;
    }

    private synchronized ThiessenCatalog load(String requestedId, String mapVersion) {
        Path map = requestedId == null ? null : maps.get(requestedId);
        if (map == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "地图不存在");
        if (!ThiessenMapAvailable.readable(map)) {
            cached = null;
            loadedVersion = null;
            basinLayers.clear();
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "未启用泰森多边形，请检查地图文件");
        }
        try {
            List<Object> current = version(map);
            if (!current.equals(loadedVersion)) {
                ThiessenCatalog next = new ThiessenCatalog(mapper, map, scheme, window, timeType);
                if (!current.equals(version(map))) throw new java.io.IOException("读取时文件已变化");
                cached = next;
                basinLayers.clear();
                loadedVersion = current;
            }
        } catch (Exception failure) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "请检查泰森地图与方案配置", failure);
        }
        if (mapVersion != null && !cached.mapVersion.equals(mapVersion)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "地图已更新，请重新加载");
        }
        return cached;
    }

    @GetMapping({"/api/gis/thiessen/regions", "/forecast/thiessen/regions"})
    public ObjectNode regions(@RequestParam String mapId,
                              @RequestParam(required = false) String mapVersion) {
        ThiessenCatalog catalog = load(mapId, mapVersion);
        ObjectNode result = mapper.createObjectNode().put("mapId", mapId).put("mapVersion", catalog.mapVersion);
        result.set("regions", mapper.valueToTree(catalog.regions.values()));
        result.set("steps", mapper.valueToTree(catalog.steps));
        return result;
    }

    @GetMapping({"/api/gis/thiessen/regions/{regionId}/stations", "/forecast/thiessen/regions/{regionId}/stations"})
    public ObjectNode stationList(@PathVariable String regionId, @RequestParam String mapId,
                                  @RequestParam String mapVersion, @RequestParam(required = false) String type) throws IOException {
        if (type != null && !"day".equals(type) && !"hour".equals(type)) throw new IllegalArgumentException("无效的方案类型");
        ThiessenCatalog catalog = load(mapId, mapVersion);
        if (!catalog.regions.containsKey(regionId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "区域不存在");
        }
        ObjectNode result = mapper.createObjectNode().put("regionId", regionId)
                .put("mapVersion", catalog.mapVersion).put("associationVersion", catalog.associationVersion);
        result.put("schemeRegionId", catalog.schemeRegionId(type, regionId));
        Set<String> selected = new LinkedHashSet<>(catalog.defaultStations(type, regionId));
        GeoJsonWriter writer = new GeoJsonWriter(12);
        writer.setEncodeCRS(false);
        result.set("boundary", mapper.readTree(writer.write(catalog.regions.get(regionId).geometry)));
        Set<String> missing = new LinkedHashSet<>(selected);
        missing.removeAll(catalog.stations.keySet());
        result.set("unmatchedStationIds", mapper.valueToTree(missing));
        selected.removeAll(missing);
        boolean useGeometry = selected.isEmpty();
        // 实况面板只需配置中的原权重，雨量由原页面提供。
        ObjectNode reference = result.putObject("referenceWeights");
        for (String step : Arrays.asList("hour", "day")) {
            Map<String, Double> weights = catalog.referenceWeights.get(step + "/" + regionId);
            if (weights == null || weights.isEmpty()) continue;
            ObjectNode byStation = reference.putObject(step);
            weights.forEach((id, weight) -> byStation.put(id, weight.doubleValue()));
        }
        org.locationtech.jts.geom.Geometry region = catalog.regions.get(regionId).geometry;
        if (!region.isValid()) region = org.locationtech.jts.geom.util.GeometryFixer.fix(region);
        org.locationtech.jts.geom.prep.PreparedGeometry prepared =
                org.locationtech.jts.geom.prep.PreparedGeometryFactory.prepare(region);
        com.fasterxml.jackson.databind.node.ArrayNode rows = result.putArray("candidates");
        for (ThiessenCatalog.Feature point : catalog.stations.values()) {
            ObjectNode candidate = mapper.valueToTree(point);
            boolean inside = prepared.covers(point.geometry);
            rows.add(candidate.put("insideRegion", inside));
            if (useGeometry && inside) selected.add(point.id);
        }
        result.put("selectionSource", useGeometry ? "geometry" : "scheme");
        result.set("stationIds", mapper.valueToTree(selected));
        return result;
    }

    ObjectNode stations(String regionId, String mapId, String mapVersion) throws IOException {
        return stationList(regionId, mapId, mapVersion, null);
    }

    private ObjectNode compute(Callable<ObjectNode> task) throws IOException {
        Future<ObjectNode> job;
        try {
            job = workers.submit(task);
        } catch (RejectedExecutionException busy) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "计算繁忙，请稍后重试");
        }
        try {
            return job.get(options.timeoutSeconds, TimeUnit.SECONDS);
        } catch (TimeoutException | InterruptedException e) {
            job.cancel(true);
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "计算超时，请稍后重试");
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException) throw (RuntimeException) e.getCause();
            throw new IOException(e.getCause());
        }
    }

    private final Map<String, ObjectNode> basinLayers = new HashMap<>();

    @GetMapping({"/api/gis/thiessen/layer", "/forecast/thiessen/layer"})
    public ObjectNode layer(@RequestParam String mapId, @RequestParam(defaultValue = "hour") String type) throws IOException {
        if (!"hour".equals(type) && !"day".equals(type)) throw new IllegalArgumentException("无效的方案类型");
        final ThiessenCatalog catalog;
        synchronized (this) {
            catalog = load(mapId, null);
            ObjectNode available = basinLayers.get(type);
            if (available != null) return available;
        }
        return compute(() -> {
            ObjectNode layer = new ThiessenPreview(mapper, options).basinLayer(catalog, type);
            synchronized (this) {
                if (cached == catalog) basinLayers.put(type, layer);
            }
            return layer;
        });
    }

    public static class PreviewRequest {
        public String mapId;
        public String mapVersion;
        public String associationVersion;
        public String regionId;
        public List<String> stationIds;
    }

    @PostMapping({"/api/gis/thiessen/preview", "/forecast/thiessen/preview"})
    public ObjectNode preview(@RequestBody PreviewRequest request, HttpServletRequest http) throws IOException {
        http.setAttribute("thiessenRegion", request.regionId);
        long started = System.nanoTime();
        ThiessenCatalog catalog = load(request.mapId, request.mapVersion);
        if (request.mapVersion == null || !catalog.associationVersion.equals(request.associationVersion)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "请重新加载地图和选站配置");
        }
        try {
            ObjectNode preview = compute(() ->
                    new ThiessenPreview(mapper, options).calculate(catalog, request.regionId, request.stationIds));
            preview.put("mapId", request.mapId);
            cacheWeights(preview, owner(http));
            LOG.info("requestId={} mapVersion={} regionId={} stations={} algorithm={} repaired={} valid={} elapsedMs={}",
                    requestId(http), catalog.mapVersion, request.regionId, request.stationIds.size(), preview.get("algorithm"),
                    preview.get("geometryRepaired"), preview.get("validationPassed"), (System.nanoTime() - started) / 1000000);
            return preview;
        } catch (IllegalArgumentException invalid) {
            String message = Objects.toString(invalid.getMessage(), "计算参数无效");
            HttpStatus status = message.startsWith("未知站点") || message.equals("区域不存在") ? HttpStatus.NOT_FOUND
                    : message.matches(".*(重合|边界|投影|坐标).*") ? HttpStatus.UNPROCESSABLE_ENTITY : HttpStatus.BAD_REQUEST;
            throw new ResponseStatusException(status, message, invalid);
        } catch (IllegalStateException | org.locationtech.jts.geom.TopologyException invalid) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "分区校验失败，请核对边界与站点", invalid);
        }
    }

    private String owner(HttpServletRequest http) {
        return http.getRemoteUser() == null ? http.getSession().getId() : "user:" + http.getRemoteUser();
    }

    private synchronized void cacheWeights(ObjectNode preview, String owner) {
        java.time.Instant now = java.time.Instant.now();
        previews.values().removeIf(item -> !now.isBefore(java.time.Instant.parse(item.get("expiresAt").asText())));
        while (previews.size() >= options.maxPreviews) previews.remove(previews.keySet().iterator().next());
        String id = UUID.randomUUID().toString();
        preview.put("previewId", id).put("expiresAt", now.plusSeconds(options.previewSeconds).toString());
        ObjectNode weights = mapper.createObjectNode().put("owner", owner);
        for (String key : Arrays.asList("regionId", "stations", "mapVersion", "associationVersion",
                "algorithmVersion", "strategy", "expiresAt")) weights.set(key, preview.get(key));
        previews.put(id, weights);
    }

    private synchronized ObjectNode previewWeights(String id, String owner) {
        ObjectNode weights = previews.get(id);
        if (weights == null || !java.time.Instant.now().isBefore(java.time.Instant.parse(weights.get("expiresAt").asText()))) {
            previews.remove(id);
            throw new ResponseStatusException(HttpStatus.CONFLICT, "预览已过期，请重新计算");
        }
        if (!owner.equals(weights.get("owner").asText())) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "无权访问");
        return weights;
    }

    @GetMapping("/api/gis/thiessen/regions/{regionId}/rainfall")
    public ObjectNode rainfall(@PathVariable String regionId, @RequestParam String mapId,
                               @RequestParam String mapVersion, @RequestParam String previewId, @RequestParam String type,
                               @RequestParam int span, @RequestParam(defaultValue = "1") int intervals,
                               @RequestParam String endTime, HttpServletRequest http) throws IOException {
        ThiessenCatalog catalog = load(mapId, mapVersion);
        if (!catalog.regions.containsKey(regionId)) throw new IllegalArgumentException("无效区域");
        ObjectNode weights = previewWeights(previewId, owner(http));
        if (!regionId.equals(weights.path("regionId").asText()) || !compatible(weights, catalog)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "地图、配置或算法已变更，请重新计算");
        }
        return RainfallComparison.query(catalog, weights, type, span, intervals, endTime, options.wujiangHistory);
    }

    private String requestId(HttpServletRequest http) {
        if (http.getAttribute("thiessenId") == null) http.setAttribute("thiessenId", UUID.randomUUID().toString());
        return http.getAttribute("thiessenId").toString();
    }

    @ExceptionHandler(Exception.class)
    public org.springframework.http.ResponseEntity<ObjectNode> error(Exception failure, HttpServletRequest http) {
        HttpStatus status = HttpStatus.INTERNAL_SERVER_ERROR;
        String message = "处理失败，请联系维护人员";
        if (failure instanceof ResponseStatusException) {
            status = ((ResponseStatusException) failure).getStatus();
            message = ((ResponseStatusException) failure).getReason();
        } else if (failure instanceof IllegalArgumentException || failure instanceof org.springframework.web.bind.ServletRequestBindingException
                || failure instanceof org.springframework.http.converter.HttpMessageNotReadableException
                || failure instanceof org.springframework.beans.TypeMismatchException) {
            status = HttpStatus.BAD_REQUEST;
            message = failure instanceof IllegalArgumentException ? failure.getMessage() : "请求参数不完整或格式错误";
        }
        String id = requestId(http);
        String code = ThiessenFilter.code(status, message);
        if (status.is5xxServerError()) LOG.error("requestId={} code={}", id, code, failure);
        else LOG.warn("requestId={} code={} status={}", id, code, status.value());
        ObjectNode body = mapper.createObjectNode().put("message", message).put("code", code).put("requestId", id);
        if (http.getAttribute("thiessenRegion") != null) body.put("regionId", http.getAttribute("thiessenRegion").toString());
        return org.springframework.http.ResponseEntity.status(status).body(body);
    }
}
