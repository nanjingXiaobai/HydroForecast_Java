package com.yr.wds.xinyidai.common.cev.flood.agentdata;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/** 雅砻江梯级上下游区间及其业务站名/别名。 */
final class AgentCascadeRainfallRange {
    private static final List<Station> CASCADE = Arrays.asList(
            new Station("木绒", "木绒", "两河口"),
            new Station("长海", "长海", "杨房沟"),
            new Station("锦西", "锦西", "锦屏一级"),
            // 当前供应商方案中锦屏二级对应的可计算中间断面名为“泸宁”。
            new Station("锦东", "锦东", "锦屏二级", "泸宁"),
            new Station("官地", "官地"),
            new Station("二滩", "二滩"),
            new Station("若水", "若水", "桐子林")
    );

    private final Station upstream;
    private final Station downstream;
    private final List<Station> componentStations;

    private AgentCascadeRainfallRange(Station upstream, Station downstream,
                                      List<Station> componentStations) {
        this.upstream = upstream;
        this.downstream = downstream;
        this.componentStations = componentStations;
    }

    static AgentCascadeRainfallRange resolve(String value) {
        if (value == null || value.trim().isEmpty()) return null;
        String normalized = value.replaceAll("\\s+", "")
                .replace("区间面雨量", "")
                .replace("面雨量", "")
                .replace("未来", "")
                .replaceAll("\\d+天", "")
                .replace("的", "");
        List<Match> matched = new ArrayList<Match>();
        for (int i = 0; i < CASCADE.size(); i++) {
            int firstPosition = Integer.MAX_VALUE;
            for (String alias : CASCADE.get(i).aliases) {
                int position = normalized.indexOf(alias);
                if (position >= 0 && position < firstPosition) firstPosition = position;
            }
            if (firstPosition != Integer.MAX_VALUE) matched.add(new Match(i, firstPosition));
        }
        if (matched.isEmpty()) return null;
        if (matched.size() == 1) {
            int downstreamIndex = matched.get(0).cascadeIndex;
            if (downstreamIndex == 0) {
                throw new IllegalArgumentException("木绒是当前梯级首站，只传一个电站时无法确定其上游区间："
                        + value);
            }
            int upstreamIndex = downstreamIndex - 1;
            return new AgentCascadeRainfallRange(CASCADE.get(upstreamIndex), CASCADE.get(downstreamIndex),
                    Collections.singletonList(CASCADE.get(downstreamIndex)));
        }
        if (matched.size() > 2) {
            throw new IllegalArgumentException("区间名称包含两个以上梯级电站，请只传上、下游两个端点：" + value);
        }
        Collections.sort(matched, Comparator.comparingInt(Match::getPosition));
        int upstreamIndex = matched.get(0).cascadeIndex;
        int downstreamIndex = matched.get(1).cascadeIndex;
        if (upstreamIndex >= downstreamIndex) {
            throw new IllegalArgumentException("区间端点顺序错误，应按上游到下游传入：" + value);
        }
        return new AgentCascadeRainfallRange(CASCADE.get(upstreamIndex), CASCADE.get(downstreamIndex),
                new ArrayList<Station>(CASCADE.subList(upstreamIndex + 1, downstreamIndex + 1)));
    }

    /** 未来查询专用首站适配：该站单站面雨量即其以上汇水范围面雨量。 */
    static AgentCascadeRainfallRange resolveFirstStationAbove(String value) {
        if (value == null) return null;
        String name = value.replaceAll("\\s+", "");
        if (!Arrays.asList("木绒", "两河口", "木绒以上", "两河口以上").contains(name)) return null;
        Station first = CASCADE.get(0);
        return new AgentCascadeRainfallRange(null, first, Collections.singletonList(first));
    }

    private static final class Match {
        private final int cascadeIndex;
        private final int position;

        private Match(int cascadeIndex, int position) {
            this.cascadeIndex = cascadeIndex;
            this.position = position;
        }

        private int getPosition() { return position; }
    }

    String getName() {
        if (upstream == null) return downstream.name + "以上";
        return upstream.name + "到" + downstream.name;
    }

    List<Station> getComponentStations() {
        return Collections.unmodifiableList(componentStations);
    }

    static final class Station {
        private final String name;
        private final List<String> aliases;

        private Station(String name, String... aliases) {
            this.name = name;
            this.aliases = Arrays.asList(aliases);
        }

        String getName() { return name; }
        List<String> getAliases() { return aliases; }
    }
}
