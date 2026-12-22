package com.yr.wds.xinyidai.common.cev.flood.thiessen;

import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.CoordinateSequence;
import org.locationtech.jts.geom.CoordinateSequenceFilter;
import org.locationtech.proj4j.*;

import java.util.Locale;

final class LocalProjection {
    final String parameters;
    private final CoordinateTransform forward;
    private final CoordinateTransform inverse;

    LocalProjection(Coordinate center) {
        parameters = String.format(Locale.ROOT,
                "+proj=laea +lat_0=%.12f +lon_0=%.12f +datum=WGS84 +units=m +no_defs", center.y, center.x);
        CRSFactory factory = new CRSFactory();
        CoordinateReferenceSystem source = factory.createFromParameters("WGS84", "+proj=longlat +datum=WGS84");
        CoordinateReferenceSystem local = factory.createFromParameters("LOCAL_LAEA", parameters);
        CoordinateTransformFactory transforms = new CoordinateTransformFactory();
        forward = transforms.createTransform(source, local);
        inverse = transforms.createTransform(local, source);
    }

    Geometry project(Geometry source) {
        return transform(source, forward, 0);
    }

    Geometry geographic(Geometry source) {
        return transform(source, inverse, 4326);
    }

    private Geometry transform(Geometry source, CoordinateTransform transform, int srid) {
        Geometry result = source.copy();
        result.apply(new CoordinateSequenceFilter() {
            final ProjCoordinate input = new ProjCoordinate();
            final ProjCoordinate output = new ProjCoordinate();
            final ProjCoordinate check = new ProjCoordinate();

            public void filter(CoordinateSequence seq, int i) {
                input.setValue(seq.getX(i), seq.getY(i));
                transform.transform(input, output);
                if (transform == inverse) {
                    // LAEA 反算纬度使用近似级数，按正投影残差再校正一次。
                    forward.transform(output, check);
                    input.setValue(2 * seq.getX(i) - check.x, 2 * seq.getY(i) - check.y);
                    inverse.transform(input, output);
                }
                if (!Double.isFinite(output.x) || !Double.isFinite(output.y)) {
                    throw new IllegalArgumentException("投影坐标超出范围");
                }
                seq.setOrdinate(i, 0, output.x);
                seq.setOrdinate(i, 1, output.y);
            }

            public boolean isDone() { return false; }
            public boolean isGeometryChanged() { return true; }
        });
        result.setSRID(srid);
        return result;
    }
}
