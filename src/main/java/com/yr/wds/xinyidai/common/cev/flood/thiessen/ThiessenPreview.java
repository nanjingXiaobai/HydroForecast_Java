package com.yr.wds.xinyidai.common.cev.flood.thiessen;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.locationtech.jts.geom.*;
import org.locationtech.jts.geom.util.GeometryFixer;
import org.locationtech.jts.io.geojson.GeoJsonWriter;
import org.locationtech.jts.operation.valid.IsValidOp;
import org.locationtech.jts.operation.valid.TopologyValidationError;

import java.io.IOException;
import java.util.*;

final class ThiessenPreview {
    private final ObjectMapper mapper;

    static final String VERSION = "1.1";
    private final ThiessenOptions options;

    ThiessenPreview(ObjectMapper mapper, ThiessenOptions options) {
        this.options = options;
        this.mapper = mapper;
    }

    ObjectNode calculate(ThiessenCatalog catalog, String regionId, List<String> ids) throws IOException {
        ThiessenCatalog.Feature region = catalog.regions.get(regionId);
        if (region == null) throw new IllegalArgumentException("区域不存在");
        return calculate(catalog, region, ids);
    }

    // 全流域仅用于实况展示，独立于区间试算。
    ObjectNode basinLayer(ThiessenCatalog catalog, String type) throws IOException {
        if (catalog.basin == null) throw new IllegalArgumentException("缺少流域边界");
        Set<String> ids = catalog.basinStations.get(type);
        boolean useMap = ids == null || ids.isEmpty();
        if (useMap) ids = catalog.stations.keySet();
        ObjectNode result = calculate(catalog, catalog.basin, new ArrayList<>(ids));
        if (result.path("requiresReview").asBoolean()) throw new IllegalStateException("流域边界修复需要核对");
        ObjectNode layer = (ObjectNode) result.get("geojson");
        layer.put("selectionSource", useMap ? "map" : "scheme");
        layer.put("scope", "basin").put("schemeType", type).put("stationCount", ids.size()).put("mapVersion", catalog.mapVersion);
        ArrayNode faces = (ArrayNode) layer.get("features");
        for (int i = faces.size() - 1; i >= 0; i--) {
            if (!faces.get(i).hasNonNull("geometry")) {
                faces.remove(i);
                continue;
            }
            ObjectNode props = (ObjectNode) faces.get(i).get("properties");
            props.remove("regionId");
            props.put("basinId", catalog.basin.id);
        }
        return layer;
    }

    private ObjectNode calculate(ThiessenCatalog catalog, ThiessenCatalog.Feature region, List<String> ids) throws IOException {
        String regionId = region.id;
        if (ids == null || ids.isEmpty()) throw new IllegalArgumentException("请选择 1 个或更多雨量站");
        if (ids.size() > options.maxStations) {
            throw new IllegalArgumentException("关联站不能超过 " + options.maxStations + " 个");
        }
        ObjectNode result = mapper.createObjectNode();
        ArrayNode warnings = result.putArray("warnings");
        Geometry source = region.geometry;
        if (source.getNumPoints() > options.maxVertices) throw new IllegalArgumentException("区域顶点数超过上限");
        TopologyValidationError error = new IsValidOp(source).getValidationError();
        Geometry boundary = error == null ? source.copy() : GeometryFixer.fix(source);
        if (!(boundary instanceof Polygonal) || boundary.isEmpty() || !boundary.isValid()) {
            throw new IllegalArgumentException("区域边界修复失败：" + region.name);
        }
        LocalProjection projection = new LocalProjection(boundary.getCentroid().getCoordinate());
        Geometry projected = projection.project(boundary);
        // 区间和全流域的相接折线在投影后可能相交，只允许极小面积差。
        boolean projectionRepaired = !projected.isValid();
        if (projectionRepaired) {
            double original = projected.getArea();
            projected = GeometryFixer.fix(projected);
            if (!(projected instanceof Polygonal) || Math.abs(original - projected.getArea()) > original * 1e-8) {
                throw new IllegalArgumentException("投影边界修复面积偏差过大：" + region.name);
            }
            warnings.add("已修复投影后的边界相交：" + region.name);
        }
        double area = projected.getArea();
        if (!projected.isValid() || !(area > 0 && Double.isFinite(area))) {
            throw new IllegalArgumentException("投影后区域无效：" + region.name);
        }
        boolean review = false;
        if (error != null) {
            double before = projection.project(source).getArea();
            review = Math.abs(before - area) > area * options.repairRatio || boundary.getNumGeometries() < source.getNumGeometries();
            Coordinate at = error.getCoordinate();
            String reason = error.getErrorType() == TopologyValidationError.RING_SELF_INTERSECTION
                    || error.getErrorType() == TopologyValidationError.SELF_INTERSECTION ? "边界自相交" : "边界拓扑异常";
            if (at != null && Double.isFinite(at.x) && Double.isFinite(at.y)) {
                reason += String.format(Locale.ROOT, "（经度 %.6f，纬度 %.6f）", at.x, at.y);
            }
            warnings.add("已修复：" + reason);
            if (review) warnings.add("修复前后面积或面部件变化明显，请人工核对");
            result.putObject("repairInfo").put("reason", reason).put("errorType", error.getMessage())
                    .put("originalValid", false).put("repairedValid", true)
                    .put("originalParts", source.getNumGeometries()).put("repairedParts", boundary.getNumGeometries())
                    .put("originalAreaM2", before).put("repairedAreaM2", area);
        }

        Map<String, Coordinate> sites = new LinkedHashMap<>();
        for (String id : ids) {
            ThiessenCatalog.Feature station = catalog.stations.get(id);
            if (station == null) throw new IllegalArgumentException("未知站点：" + id);
            Coordinate coordinate = projection.project(station.geometry).getCoordinate();
            for (Map.Entry<String, Coordinate> prior : sites.entrySet()) {
                double distance = coordinate.distance(prior.getValue());
                if (distance > 0 && distance <= options.nearMeters && warnings.size() < 30) {
                    warnings.add("站点距离过近：" + catalog.stations.get(prior.getKey()).name + "、" + station.name
                            + String.format(Locale.ROOT, "（%.3f 米）", distance));
                }
            }
            if (sites.put(id, coordinate) != null) throw new IllegalArgumentException("重复站点：" + id);
            if (station.coordinateMismatch) warnings.add(station.name + " 的属性坐标与地图点不一致，采用地图点");
        }
        VoronoiEngine.Partition partition = VoronoiEngine.calculate(projected, sites, options.lineMeters);
        if (partition.fallbackReason != null) warnings.add("已使用半平面法重算：" + partition.fallbackReason);
        result.put("regionId", region.id).put("regionName", region.name).put("regionAreaKm2", area / 1e6)
                .put("stationCount", ids.size()).put("weightSum", partition.weightSum)
                .put("algorithm", partition.algorithm).put("algorithmVersion", VERSION).put("strategy", options.strategy())
                .put("projectionRepair", projectionRepaired).put("projection", projection.parameters).put("geometryRepaired", error != null)
                .put("requiresReview", review).put("validationPassed", true)
                .put("mapVersion", catalog.mapVersion).put("associationVersion", catalog.associationVersion);
        result.set("diagnostics", mapper.valueToTree(partition));
        GeoJsonWriter writer = new GeoJsonWriter(12);
        writer.setEncodeCRS(false);
        writer.setForceCCW(true);
        if (error != null) result.set("repairedBoundary", mapper.readTree(writer.write(boundary)));
        ArrayNode features = result.putObject("geojson").put("type", "FeatureCollection").putArray("features");
        ArrayNode stations = result.putArray("stations");
        int positive = 0;
        for (String id : ids) {
            ThiessenCatalog.Feature station = catalog.stations.get(id);
            Geometry face = partition.cells.get(id);
            double controlled = face.getArea();
            ObjectNode row = stations.addObject().put("stationId", id).put("stationName", station.name)
                    .put("insideRegion", boundary.covers(station.geometry)).put("areaKm2", controlled / 1e6)
                    .put("weight", controlled / area).put("status", controlled > 0 ? "OK" : "ZERO_AREA");
            ObjectNode feature = features.addObject().put("type", "Feature").put("id", regionId + ":" + id);
            feature.set("properties", row.deepCopy().put("regionId", regionId).put("element", "thiessen"));
            if (controlled == 0) {
                feature.putNull("geometry");
            } else {
                positive++;
                Geometry geographic = projection.geographic(face);
                // 米制裁剪产生的极近交点反投影后可能重合。按输出精度修复显示副本，面积仍取原始米制面。
                geographic = org.locationtech.jts.precision.GeometryPrecisionReducer.reducePointwise(
                        geographic, new PrecisionModel(1e12));
                if (!geographic.isValid()) {
                    double originalArea = geographic.getArea();
                    geographic = GeometryFixer.fix(geographic);
                    if (geographic.isEmpty() || !geographic.isValid()
                            || Math.abs(geographic.getArea() - originalArea) > Math.max(1e-14, originalArea * 1e-8)) {
                        throw new IllegalStateException("控制面反投影异常：" + id);
                    }
                    warnings.add(station.name + " 的显示轮廓已修复");
                }
                feature.set("geometry", mapper.readTree(writer.write(geographic)));
            }
        }
        result.put("positiveStationCount", positive);
        return result;
    }
}
