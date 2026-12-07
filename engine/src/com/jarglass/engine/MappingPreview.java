package com.jarglass.engine;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Builds a JSON-serialisable preview/summary of one Minecraft mapping set, and compares two sets mapped from
 * the same source namespace (e.g. Mojang vs. Yarn, both from Intermediary) for the Mapping Manager screen.
 * Never guesses: a failed download/parse is reported as a failure with the real error message, not silently
 * swapped for another source.
 */
final class MappingPreview {
    private MappingPreview() {}

    static Map<String, Object> build(MappingProvider mp, String sourceNs, String target, String version) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("target", target);
        try {
            Mappings m = mp.load(sourceNs, target, version);
            out.put("ok", true);
            out.put("label", m.label);
            out.put("classCount", m.classes.size());
            out.put("methodCount", m.methods.size());
            out.put("fieldCount", m.fields.size());
            List<Map<String, String>> sample = new ArrayList<>();
            m.classes.entrySet().stream().sorted(Map.Entry.comparingByKey()).limit(80)
                    .forEach(e -> sample.add(Map.of("from", e.getKey().replace('/', '.'), "to", e.getValue().replace('/', '.'))));
            out.put("sampleClasses", sample);
            out.put("_classes", m.classes); // full map — read by compare() below, stripped before the result is emitted
        } catch (Exception e) {
            out.put("ok", false);
            out.put("error", e.getMessage() != null ? e.getMessage() : e.toString());
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> compare(Map<String, Object> a, Map<String, Object> b) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (!Boolean.TRUE.equals(a.get("ok")) || !Boolean.TRUE.equals(b.get("ok"))) {
            out.put("comparable", false);
            return out;
        }
        Map<String, String> ca = (Map<String, String>) a.get("_classes");
        Map<String, String> cb = (Map<String, String>) b.get("_classes");
        List<Map<String, String>> diffs = new ArrayList<>();
        int sameCount = 0;
        for (Map.Entry<String, String> e : ca.entrySet()) {
            String other = cb.get(e.getKey());
            if (other == null) continue;
            if (other.equals(e.getValue())) {
                sameCount++;
            } else if (diffs.size() < 120) {
                Map<String, String> d = new LinkedHashMap<>();
                d.put("runtime", e.getKey().replace('/', '.'));
                d.put("a", e.getValue().replace('/', '.'));
                d.put("b", other.replace('/', '.'));
                diffs.add(d);
            }
        }
        out.put("comparable", true);
        out.put("sameCount", sameCount);
        out.put("differentCount", diffs.size());
        out.put("differences", diffs);
        return out;
    }
}
