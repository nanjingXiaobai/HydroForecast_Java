package com.yr.wds.xinyidai.common.cev.flood.agentdata;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** 配置名称的安全模糊匹配：精确优先，只有唯一命中时才接受模糊结果。 */
final class AgentConfigurationNameMatcher {
    private AgentConfigurationNameMatcher() {}

    static String resolve(String requestedName, Collection<String> configuredNames,
                          String label, String... removableSuffixes) {
        String requested = requestedName == null ? "" : requestedName.trim();
        if (requested.isEmpty()) return null;
        List<String> names = unique(configuredNames);
        for (String name : names) if (requested.equals(name)) return name;

        String normalizedRequested = normalize(requested, removableSuffixes);
        if (normalizedRequested.isEmpty()) return null;
        List<String> normalizedMatches = new ArrayList<String>();
        for (String name : names) {
            if (normalizedRequested.equals(normalize(name, removableSuffixes))) {
                normalizedMatches.add(name);
            }
        }
        if (normalizedMatches.size() == 1) return normalizedMatches.get(0);
        if (normalizedMatches.size() > 1) throw ambiguous(requested, label, normalizedMatches);

        List<String> containsMatches = new ArrayList<String>();
        for (String name : names) {
            String normalizedName = normalize(name, removableSuffixes);
            if (normalizedName.contains(normalizedRequested)
                    || normalizedRequested.contains(normalizedName)) {
                containsMatches.add(name);
            }
        }
        if (containsMatches.size() == 1) return containsMatches.get(0);
        if (containsMatches.size() > 1) throw ambiguous(requested, label, containsMatches);
        return null;
    }

    private static IllegalArgumentException ambiguous(String requested, String label,
                                                       List<String> matches) {
        return new IllegalArgumentException("名称“" + requested + "”可匹配多个" + label
                + "：" + join(matches) + "；请传更完整名称");
    }

    private static String normalize(String value, String... removableSuffixes) {
        String result = value.trim().toLowerCase(Locale.CHINA)
                .replaceAll("\\s+", "")
                .replace('（', '(').replace('）', ')')
                .replace('－', '-').replace('—', '-').replace('–', '-')
                .replace('，', '、');
        boolean changed;
        do {
            changed = false;
            for (String suffix : removableSuffixes) {
                if (suffix != null && !suffix.isEmpty() && result.endsWith(suffix)) {
                    result = result.substring(0, result.length() - suffix.length());
                    changed = true;
                }
            }
        } while (changed && !result.isEmpty());
        return result;
    }

    private static List<String> unique(Collection<String> values) {
        Set<String> unique = new LinkedHashSet<String>();
        if (values != null) {
            for (String value : values) {
                if (value != null && !value.trim().isEmpty()) unique.add(value.trim());
            }
        }
        return new ArrayList<String>(unique);
    }

    private static String join(List<String> values) {
        StringBuilder result = new StringBuilder();
        for (String value : values) {
            if (result.length() > 0) result.append('、');
            result.append(value);
        }
        return result.toString();
    }
}
