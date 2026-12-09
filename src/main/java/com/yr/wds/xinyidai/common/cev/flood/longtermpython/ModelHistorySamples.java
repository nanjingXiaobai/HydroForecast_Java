package com.yr.wds.xinyidai.common.cev.flood.longtermpython;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.*;

/** User-authorized model-delivery history, isolated by station. Never writes to the database. */
final class ModelHistorySamples {
    static Map<String, Map<YearMonth, Double>> load(String stationId) {
        return load(stationId, Paths.get(System.getProperty("user.dir"), "conf", "longtermpython"));
    }

    static Map<String, Map<YearMonth, Double>> load(String stationId, Path historyDirectory) {
        if (!Arrays.asList("murong", "changhai", "ertan", "deyu", "baan", "suwalong").contains(stationId)) return Collections.emptyMap();
        String resource = "/longtermpython/history/" + stationId + ".csv";
        Path external = historyDirectory.resolve(stationId + ".csv").toAbsolutePath().normalize();
        String source = resource;
        InputStream stream;
        // An existing but invalid external file is an operations error, not permission to use stale data.
        if (Files.exists(external, LinkOption.NOFOLLOW_LINKS)) {
            source = external.toString();
            try { stream = Files.newInputStream(external); }
            catch (IOException ex) { throw new IllegalStateException("无法读取外部历史样本: " + source, ex); }
        } else {
            stream = ModelHistorySamples.class.getResourceAsStream(resource);
        }
        if (stream == null) throw new IllegalStateException("后台缺少本站历史样本资源: " + source);
        Map<String, Map<YearMonth, Double>> series = new LinkedHashMap<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            String header = reader.readLine();
            if (header == null) throw new IOException("样本为空");
            String[] columns = header.replace("\uFEFF", "").split(",", -1);
            if (columns.length < 2 || !"time".equals(columns[0]) || !"inflow".equals(columns[1]))
                throw new IOException("样本表头无效");
            for (int i = 1; i < columns.length; i++) {
                if (series.put(columns[i], new LinkedHashMap<>()) != null) throw new IOException("样本字段重复");
            }
            Set<YearMonth> months = new HashSet<>();
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.trim().isEmpty()) continue;
                String[] cells = line.split(",", -1);
                if (cells.length != columns.length) throw new IOException("样本列数错误");
                LocalDate date = LocalDate.parse(cells[0]);
                YearMonth month = YearMonth.from(date);
                if (date.getDayOfMonth() != 1 || !months.add(month)) throw new IOException("样本月份无效或重复: " + cells[0]);
                for (int i = 1; i < columns.length; i++) {
                    double value = Double.parseDouble(cells[i]);
                    if (!Double.isFinite(value) || (i == 1 && value < 0)) throw new IOException("样本数值无效: " + cells[0] + "/" + columns[i]);
                    series.get(columns[i]).put(month, value);
                }
            }
            if (months.isEmpty()) throw new IOException("样本没有数据记录");
        } catch (IOException | IllegalArgumentException ex) {
            throw new IllegalStateException("读取历史样本失败: " + source + ": " + ex.getMessage(), ex);
        }
        return series;
    }

    static void supplement(String label, Map<YearMonth, Double> database, Map<YearMonth, Double> sample,
                           YearMonth first, YearMonth endExclusive, List<String> warnings) {
        if (sample == null) return;
        List<String> months = new ArrayList<>();
        for (Map.Entry<YearMonth, Double> entry : sample.entrySet()) {
            YearMonth month = entry.getKey();
            if (month.isBefore(first) || !month.isBefore(endExclusive)) continue;
            Double original = database.get(month);
            if (original == null || !Double.isFinite(original)) {
                database.put(month, entry.getValue());
                months.add(month.toString());
            }
        }
        if (!months.isEmpty()) warnings.add(label + "采用模型交付历史样本补充" + months.size() + "个月：" + String.join("、", months));
    }
}
