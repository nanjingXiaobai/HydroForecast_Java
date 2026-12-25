package com.yr.wds.xinyidai.common.cev.flood.thiessen;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "thiessen")
public class ThiessenOptions {
    boolean wujiangHistory;
    public void setWujiangHistory(boolean enabled) { wujiangHistory = enabled; }

    int maxStations = 500, maxVertices = 500000, maxPreviews = 256, previewSeconds = 1800;
    int concurrency = 2, timeoutSeconds = 30, maxRequestBytes = 65536;
    double nearMeters = 1, lineMeters = 0.01, repairRatio = 0.001;

    private int positive(int n) {
        if (n < 1) throw new IllegalArgumentException("泰森容量和超时配置必须大于零");
        return n;
    }
    private double threshold(double n) {
        if (!Double.isFinite(n) || n < 0) throw new IllegalArgumentException("泰森阈值无效");
        return n;
    }
    public void setMaxStations(int n) { maxStations = positive(n); }
    public void setMaxVertices(int n) { maxVertices = positive(n); }
    public void setMaxPreviews(int n) { maxPreviews = positive(n); }
    public void setPreviewSeconds(int n) { previewSeconds = positive(n); }
    public void setConcurrency(int n) { concurrency = positive(n); }
    public void setTimeoutSeconds(int n) { timeoutSeconds = positive(n); }
    public void setMaxRequestBytes(int n) { maxRequestBytes = positive(n); }
    public void setNearMeters(double n) { nearMeters = threshold(n); }
    public void setLineMeters(double n) { lineMeters = threshold(n); }
    public void setRepairRatio(double n) { repairRatio = threshold(n); }
    String strategy() { return "LAEA/GeometryFixer/" + repairRatio + "/" + lineMeters + "/" + nearMeters; }
}
