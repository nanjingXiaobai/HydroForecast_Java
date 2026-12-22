package com.yr.wds.xinyidai.common.cev.flood.thiessen;

import org.springframework.http.HttpStatus;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingResponseWrapper;
import javax.servlet.*;
import javax.servlet.http.*;
import java.io.*;
import java.util.UUID;
import java.util.zip.GZIPOutputStream;

/** 只处理泰森接口，避免改变原站点接口的请求及响应。 */
final class ThiessenFilter extends OncePerRequestFilter {
    private final ThiessenOptions options;

    ThiessenFilter(ThiessenOptions options) { this.options = options; }

    static String code(HttpStatus status, String message) {
        String m = String.valueOf(message);
        switch (status.value()) {
            case 400: return m.contains("重复站点") ? "DUPLICATE_STATION_ID" :
                    m.contains("请选择 1") ? "EMPTY_STATIONS" : "INVALID_REQUEST";
            case 403: return "ACCESS_DENIED";
            case 404: return m.contains("地图") ? "MAP_NOT_FOUND" : m.contains("站点") ?
                    "STATION_NOT_FOUND" : m.contains("区域") ? "REGION_NOT_FOUND" : "RESULT_NOT_FOUND";
            case 409: return m.contains("过期") ? "PREVIEW_EXPIRED" : "VERSION_CONFLICT";
            case 422: return m.contains("重合") ? "COINCIDENT_STATIONS" : m.contains("确认") ?
                    "REPAIR_CONFIRMATION_REQUIRED" : m.contains("投影") ? "CRS_TRANSFORM_FAILED" :
                    m.contains("分区") ? "PARTITION_VALIDATION_FAILED" : "INVALID_REGION_GEOMETRY";
            case 503: return "SERVICE_BUSY";
            default: return "INTERNAL_ERROR";
        }
    }

    @Override protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        String id = UUID.randomUUID().toString();
        req.setAttribute("thiessenId", id);
        res.setHeader("X-Request-Id", id);
        res.setHeader("Cache-Control", "no-store");
        if ("POST".equals(req.getMethod())) {
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            byte[] block = new byte[4096];
            int n;
            ServletInputStream input = req.getInputStream();
            while ((n = input.read(block)) != -1) {
                if (body.size() + n > options.maxRequestBytes) {
                    res.setStatus(413);
                    res.setContentType("application/json;charset=UTF-8");
                    res.getWriter().write("{\"code\":\"INVALID_REQUEST\",\"message\":\"请求体超过上限\",\"requestId\":\"" + id + "\"}");
                    return;
                }
                body.write(block, 0, n);
            }
            ByteArrayInputStream data = new ByteArrayInputStream(body.toByteArray());
            req = new HttpServletRequestWrapper(req) {
                @Override public ServletInputStream getInputStream() {
                    return new ServletInputStream() {
                        public boolean isFinished() { return data.available() == 0; }
                        public boolean isReady() { return true; }
                        public void setReadListener(ReadListener l) { throw new UnsupportedOperationException(); }
                        public int read() { return data.read(); }
                        public int read(byte[] b, int off, int len) { return data.read(b, off, len); }
                    };
                }
            };
        }
        res.addHeader("Vary", "Accept-Encoding");
        String accept = req.getHeader("Accept-Encoding");
        if (accept == null || !java.util.Arrays.stream(accept.split(",")).anyMatch(v -> v.trim().equalsIgnoreCase("gzip"))) {
            chain.doFilter(req, res);
            return;
        }
        ContentCachingResponseWrapper cached = new ContentCachingResponseWrapper(res);
        chain.doFilter(req, cached);
        if (cached.getContentSize() < 2048 || res.containsHeader("Content-Encoding") || res.isCommitted()) {
            cached.copyBodyToResponse();
            return;
        }
        res.setHeader("Content-Encoding", "gzip");
        try (GZIPOutputStream zip = new GZIPOutputStream(res.getOutputStream())) {
            zip.write(cached.getContentAsByteArray());
        }
    }
}
