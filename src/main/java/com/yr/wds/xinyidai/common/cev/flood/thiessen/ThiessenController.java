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

@EnableConfigurationProperties(ThiessenOptions.class)
@RestController
@RequestMapping("/api/gis/thiessen")
public class ThiessenController {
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
        bean.addUrlPatterns("/api/gis/thiessen/*");
        return bean;
    }

    private boolean compatible(ObjectNode data, ThiessenCatalog catalog) {
        return catalog.mapVersion.equals(data.path("mapVersion").asText())
                && catalog.associationVersion.equals(data.path("associationVersion").asText())
                && ThiessenPreview.VERSION.equals(data.path("algorithmVersion").asText())
                && options.strategy().equals(data.path("strategy").asText());
    }

    private final ObjectMapper mapper;
    private final Path map;
    private final Path scheme;
    private Path observationScheme;

    @Value("${thiessen.observation-scheme-file:conf/forecast/HFSchemeConf.xml}")
    void setObservationScheme(String path) { observationScheme = Paths.get(path); }
    private final Path window;
    private final String mapId;
    private final String timeType;
    private ThiessenCatalog cached;
    private List<Object> loadedVersion;
    // 仅为旧雨量对比接口保留限时权重，不缓存图形，不写磁盘。
    private final Map<String, ObjectNode> previews = new LinkedHashMap<>();

    public ThiessenController(ObjectMapper mapper,
            @Value("${thiessen.map-file:conf/forecast/thiessen/wujiangChongqing.json}") String mapFile,
            @Value("${thiessen.scheme-file:conf/forecast/thiessen/HFSchemeConf.xml}") String schemeFile,
            @Value("${thiessen.map-id:wujiangChongqing}") String mapId,
            @Value("${thiessen.time-type:RSHour}") String timeType,
            @Value("${thiessen.window-file:conf/forecast/thiessen/HFWindowConf.xml}") String windowFile) {
        this.mapper = mapper;
        this.map = Paths.get(mapFile);
        this.scheme = Paths.get(schemeFile);
        this.observationScheme = this.scheme;
        this.window = Paths.get(windowFile);
        this.mapId = mapId;
        this.timeType = timeType;
        if (!mapId.matches("[a-zA-Z0-9_-]+")) throw new IllegalArgumentException("地图编号无效");
    }

    private List<Object> version() throws java.io.IOException {
        BasicFileAttributes a = Files.readAttributes(map, BasicFileAttributes.class);
        BasicFileAttributes b = Files.readAttributes(scheme, BasicFileAttributes.class);
        BasicFileAttributes obs = Files.readAttributes(observationScheme, BasicFileAttributes.class);
        return Arrays.asList(obs.lastModifiedTime(), obs.size(), obs.fileKey(), a.lastModifiedTime(), a.size(), a.fileKey(), b.lastModifiedTime(), b.size(), b.fileKey(),
                Files.getLastModifiedTime(window));
    }

    private synchronized ThiessenCatalog load(String requestedId, String mapVersion) {
        if (!mapId.equals(requestedId)) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "地图不存在");
        try {
            List<Object> current = version();
            if (!current.equals(loadedVersion)) {
                ThiessenCatalog next = new ThiessenCatalog(mapper, map, scheme, window, timeType, observationScheme);
                if (!current.equals(version())) throw new java.io.IOException("读取时文件已变化");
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

    @GetMapping("/regions")
    public ObjectNode regions(@RequestParam String mapId,
                              @RequestParam(required = false) String mapVersion) {
        ThiessenCatalog catalog = load(mapId, mapVersion);
        ObjectNode result = mapper.createObjectNode().put("mapId", mapId).put("mapVersion", catalog.mapVersion);
        result.set("regions", mapper.valueToTree(catalog.regions.values()));
        result.set("steps", mapper.valueToTree(catalog.steps));
        return result;
    }

    @GetMapping("/regions/{regionId}/stations")
    public ObjectNode stations(@PathVariable String regionId, @RequestParam String mapId,
                               @RequestParam String mapVersion) throws IOException {
        ThiessenCatalog catalog = load(mapId, mapVersion);
        if (!catalog.regions.containsKey(regionId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "区域不存在");
        }
        ObjectNode result = mapper.createObjectNode().put("regionId", regionId)
                .put("mapVersion", catalog.mapVersion).put("associationVersion", catalog.associationVersion);
        Set<String> selected = new LinkedHashSet<>(catalog.defaults.getOrDefault(regionId, Collections.emptySet()));
        GeoJsonWriter writer = new GeoJsonWriter(12);
        writer.setEncodeCRS(false);
        result.set("boundary", mapper.readTree(writer.write(catalog.regions.get(regionId).geometry)));
        Set<String> missing = new LinkedHashSet<>(selected);
        missing.removeAll(catalog.stations.keySet());
        result.set("unmatchedStationIds", mapper.valueToTree(missing));
        selected.removeAll(missing);
        result.set("stationIds", mapper.valueToTree(selected));
        // 实况面板只需配置中的原权重，雨量由原页面提供。
        ObjectNode reference = result.putObject("referenceWeights");
        for (String type : Arrays.asList("hour", "day")) {
            Map<String, Double> weights = catalog.referenceWeights.get(type + "/" + regionId);
            if (weights == null || weights.isEmpty()) continue;
            ObjectNode byStation = reference.putObject(type);
            weights.forEach((id, weight) -> byStation.put(id, weight.doubleValue()));
        }
        org.locationtech.jts.geom.Geometry region = catalog.regions.get(regionId).geometry;
        if (!region.isValid()) region = org.locationtech.jts.geom.util.GeometryFixer.fix(region);
        org.locationtech.jts.geom.prep.PreparedGeometry prepared =
                org.locationtech.jts.geom.prep.PreparedGeometryFactory.prepare(region);
        com.fasterxml.jackson.databind.node.ArrayNode rows = result.putArray("candidates");
        for (ThiessenCatalog.Feature point : catalog.stations.values()) {
            ObjectNode candidate = mapper.valueToTree(point);
            rows.add(candidate.put("insideRegion", prepared.covers(point.geometry)));
        }
        return result;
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

    @GetMapping("/layer")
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

    @PostMapping("/preview")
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
            preview.put("mapId", mapId);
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

    @GetMapping("/regions/{regionId}/rainfall")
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
