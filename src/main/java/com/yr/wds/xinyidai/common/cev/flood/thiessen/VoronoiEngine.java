package com.yr.wds.xinyidai.common.cev.flood.thiessen;

import org.locationtech.jts.algorithm.Orientation;
import org.locationtech.jts.geom.*;
import org.locationtech.jts.geom.util.PolygonExtracter;
import org.locationtech.jts.operation.overlayng.OverlayNG;
import org.locationtech.jts.operation.overlayng.OverlayNGRobust;
import org.locationtech.jts.triangulate.VoronoiDiagramBuilder;

import java.util.*;

final class VoronoiEngine {
    static final class Partition {
        final Map<String, Geometry> cells = new LinkedHashMap<>();
        final String algorithm;
        public String fallbackReason;
        public double coverageErrorM2;
        public double overlapM2;
        public double areaDifferenceM2;
        public double weightSum;

        Partition(String algorithm) {
            this.algorithm = algorithm;
        }

        void validate(Geometry region, Set<String> ids) {
            if (!cells.keySet().equals(ids)) throw new IllegalStateException("控制面与站点不匹配");
            double area = region.getArea();
            double total = 0;
            List<Geometry> faces = new ArrayList<>();
            for (Geometry face : cells.values()) {
                if (face.isEmpty()) continue;
                if (!face.isValid() || !(face.getArea() > 0 && face.getArea() <= area * (1 + 1e-12))) {
                    throw new IllegalStateException("无效的控制面");
                }
                faces.add(face);
                total += face.getArea();
            }
            if (faces.isEmpty()) throw new IllegalStateException("控制面为空");
            Geometry union = OverlayNGRobust.union(faces);
            coverageErrorM2 = OverlayNGRobust.overlay(region, union, OverlayNG.SYMDIFFERENCE).getArea();
            overlapM2 = Math.max(0, total - union.getArea());
            areaDifferenceM2 = Math.abs(total - area);
            weightSum = total / area;
            double tolerance = Math.max(0.01, area * 1e-8);
            if (!(coverageErrorM2 <= tolerance && overlapM2 <= tolerance
                    && areaDifferenceM2 <= tolerance && Math.abs(weightSum - 1) <= 1e-8)) {
                throw new IllegalStateException("泰森分区存在遗漏、重叠或面积误差");
            }
        }
    }

    static Partition calculate(Geometry region, Map<String, Coordinate> sites) {
        return calculate(region, sites, 0.01);
    }

    static Partition calculate(Geometry region, Map<String, Coordinate> sites, double lineTolerance) {
        return calculate(region, sites, lineTolerance, VoronoiEngine::diagram);
    }

    static Partition calculate(Geometry region, Map<String, Coordinate> sites, double lineTolerance,
                               java.util.function.BiFunction<Geometry, Map<Coordinate, String>, Partition> builder) {
        if (sites.isEmpty() || !region.isValid() || !(region.getArea() > 0)) {
            throw new IllegalArgumentException("请选择雨量站并检查区域边界");
        }
        Map<Coordinate, String> byPoint = new TreeMap<>();
        for (Map.Entry<String, Coordinate> site : sites.entrySet()) {
            Coordinate sitePoint = site.getValue();
            if (sitePoint == null || !Double.isFinite(sitePoint.x) || !Double.isFinite(sitePoint.y))
                throw new IllegalArgumentException("非法坐标：" + site.getKey());
            String previous = byPoint.put(site.getValue(), site.getKey());
            if (previous != null) {
                throw new IllegalArgumentException("站点坐标重合：" + previous + "、" + site.getKey());
            }
        }
        if (sites.size() == 1) {
            Partition result = new Partition("SINGLE");
            result.cells.put(sites.keySet().iterator().next(), region.copy());
            result.validate(region, sites.keySet());
            return result;
        }
        List<Coordinate> points = new ArrayList<>(byPoint.keySet());
        Envelope extent = new Envelope();
        points.forEach(extent::expandToInclude);
        Comparator<Coordinate> major = Comparator.comparingDouble(c -> extent.getWidth() >= extent.getHeight() ? c.x : c.y);
        Coordinate a = Collections.min(points, major);
        Coordinate b = Collections.max(points, major);
        boolean collinear = points.stream().allMatch(point ->
                Orientation.index(a, b, point) == 0 ||
                org.locationtech.jts.algorithm.Distance.pointToLinePerpendicular(point, a, b) <= lineTolerance);
        if (!collinear) {
            try {
                return builder.apply(region, byPoint);
            } catch (TopologyException | IllegalStateException |
                     org.locationtech.jts.triangulate.quadedge.LocateFailureException failure) {
                // 生成站映射或分区校验失败时整体重算，避免混用两套边界。
                Partition retry = halfPlanes(region, sites, "HALF_PLANE_FALLBACK");
                retry.fallbackReason = failure instanceof IllegalStateException
                        ? failure.getMessage() : failure.getClass().getSimpleName();
                return retry;
            }
        }
        return halfPlanes(region, sites, "HALF_PLANE");
    }

    private static Partition diagram(Geometry region, Map<Coordinate, String> byPoint) {
        Envelope envelope = new Envelope(region.getEnvelopeInternal());
        byPoint.keySet().forEach(envelope::expandToInclude);
        envelope.expandBy(Math.max(1, envelope.getDiameter() * 0.01));
        VoronoiDiagramBuilder builder = new VoronoiDiagramBuilder();
        builder.setSites(byPoint.keySet());
        builder.setClipEnvelope(envelope);
        Geometry diagram = builder.getDiagram(region.getFactory());
        Partition result = new Partition("THIESSEN_JTS");
        for (int i = 0; i < diagram.getNumGeometries(); i++) {
            if (Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
            Geometry face = diagram.getGeometryN(i);
            Object site = face.getUserData();
            String id = site instanceof Coordinate ? byPoint.get(site) : null;
            if (id == null || result.cells.containsKey(id)) throw new IllegalStateException("生成站映射失败");
            result.cells.put(id, intersect(region, face));
        }
        result.validate(region, new HashSet<>(byPoint.values()));
        return result;
    }

    private static Geometry intersect(Geometry region, Geometry cell) {
        Geometry clipped = OverlayNGRobust.overlay(region, cell, OverlayNG.INTERSECTION);
        if (clipped instanceof Polygonal) return clipped;
        List<?> polygons = PolygonExtracter.getPolygons(clipped);
        return region.getFactory().createMultiPolygon(polygons.toArray(new Polygon[0]));
    }

    private static Partition halfPlanes(Geometry region, Map<String, Coordinate> sites, String algorithm) {
        Partition result = new Partition(algorithm);
        GeometryFactory factory = region.getFactory();
        Coordinate[] box = factory.toGeometry(region.getEnvelopeInternal()).getCoordinates();
        for (Map.Entry<String, Coordinate> entry : sites.entrySet()) {
            Coordinate p = entry.getValue();
            List<Coordinate> vertices = Arrays.asList(box).subList(0, box.length - 1);
            for (Coordinate q : sites.values()) {
                if (Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
                if (p.equals2D(q)) continue;
                vertices = clip(vertices, p, q);
                if (vertices.size() < 3) break;
            }
            Geometry face = factory.createPolygon();
            if (vertices.size() >= 3) {
                vertices.add(vertices.get(0));
                Polygon cell = factory.createPolygon(vertices.toArray(new Coordinate[0]));
                if (cell.getArea() > 0) face = intersect(region, cell);
            }
            result.cells.put(entry.getKey(), face);
        }
        result.validate(region, sites.keySet());
        return result;
    }

    // 垂直平分线两侧的符号由点积决定，只保留靠近 p 的一侧。
    private static List<Coordinate> clip(List<Coordinate> vertices, Coordinate p, Coordinate q) {
        double midX = (p.x + q.x) / 2, midY = (p.y + q.y) / 2;
        double dx = q.x - p.x, dy = q.y - p.y;
        List<Coordinate> kept = new ArrayList<>();
        Coordinate a = vertices.get(vertices.size() - 1);
        double previous = (a.x - midX) * dx + (a.y - midY) * dy;
        for (Coordinate b : vertices) {
            double current = (b.x - midX) * dx + (b.y - midY) * dy;
            if ((previous < 0 && current > 0) || (previous > 0 && current < 0)) {
                double t = previous / (previous - current);
                kept.add(new Coordinate(a.x + t * (b.x - a.x), a.y + t * (b.y - a.y)));
            }
            if (current <= 0) kept.add(b);
            previous = current;
            a = b;
        }
        return kept;
    }
}
