package com.comicdrama.workflow.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 全剧资产库合并器（全局资产库 → 各集）。
 *
 * 合并语义（P0 定调）：
 *   - 列表型资产（characters / scenes / props 以及后续扩展的 costumes / voices 等）按条目 id 对齐；
 *     同 id（无 id 时按 name）全局条目覆盖该集条目，该集独有条目保留。
 *   - 非列表字段：全局有值时以全局为准，其余保留该集自有字段。
 * 这样「总控改一处」后，一次同步即可把改动推到全剧，同时不丢各集临时加的东西。
 */
@Service
public class SeriesLibraryService {

    private final ObjectMapper objectMapper;

    public SeriesLibraryService(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /** 合并两份资产库 JSON，返回合并后的对象（非法 JSON 视为空库，不抛异常）。 */
    public Map<String, Object> merge(String globalJson, String episodeJson) {
        Map<String, Object> global = read(globalJson);
        Map<String, Object> episode = read(episodeJson);
        Map<String, Object> merged = new LinkedHashMap<>(episode);

        Set<String> keys = new LinkedHashSet<>();
        keys.addAll(global.keySet());
        keys.addAll(episode.keySet());
        for (String key : keys) {
            Object g = global.get(key);
            Object e = episode.get(key);
            if (g instanceof List && (e == null || e instanceof List)) {
                merged.put(key, mergeList(asList(g), asList(e)));
            } else if (g != null) {
                merged.put(key, g);
            }
        }
        return merged;
    }

    /** 同 {@link #merge}，但返回 JSON 字符串（写库用）。 */
    public String mergeJson(String globalJson, String episodeJson) {
        try {
            return objectMapper.writeValueAsString(merge(globalJson, episodeJson));
        } catch (Exception e) {
            return episodeJson == null ? "{}" : episodeJson;
        }
    }

    /** 资产总数（各列表条目数之和），用于剧组概览。 */
    public int assetCount(String libraryJson) {
        int n = 0;
        for (Object v : read(libraryJson).values()) {
            if (v instanceof List) n += ((List<?>) v).size();
        }
        return n;
    }

    private static List<Object> mergeList(List<Object> global, List<Object> episode) {
        List<Object> out = new ArrayList<>(episode);
        for (Object g : global) {
            String gid = idOf(g);
            int idx = -1;
            for (int i = 0; i < out.size(); i++) {
                if (sameAsset(out.get(i), g, gid)) { idx = i; break; }
            }
            if (idx >= 0) out.set(idx, g);
            else out.add(g);
        }
        return out;
    }

    private static boolean sameAsset(Object a, Object b, String gid) {
        String aid = idOf(a);
        if (gid != null && aid != null) return gid.equals(aid);
        String an = nameOf(a);
        String bn = nameOf(b);
        return an != null && an.equals(bn);
    }

    private static String idOf(Object o) {
        Object id = field(o, "id");
        return id == null || String.valueOf(id).isBlank() ? null : String.valueOf(id);
    }

    private static String nameOf(Object o) {
        Object name = field(o, "name");
        return name == null ? null : String.valueOf(name);
    }

    private static Object field(Object o, String key) {
        return o instanceof Map ? ((Map<?, ?>) o).get(key) : null;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> asList(Object o) {
        return o instanceof List ? (List<Object>) o : new ArrayList<>();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> read(String json) {
        if (json == null || json.isBlank()) return new LinkedHashMap<>();
        try {
            JsonNode node = objectMapper.readTree(json);
            if (node.isTextual()) node = objectMapper.readTree(node.asText());
            if (!node.isObject()) return new LinkedHashMap<>();
            return objectMapper.convertValue(node, LinkedHashMap.class);
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }
}
