package com.comicdrama.workflow.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SeriesLibraryServiceTest {

    private final SeriesLibraryService service = new SeriesLibraryService(new ObjectMapper());

    @Test
    void globalOverridesSameId_butKeepsEpisodeOnlyAssets() {
        String global = """
                {"characters":[{"id":"c1","name":"林夏","prompt":"新定妆"}],
                 "scenes":[{"id":"s1","name":"天台"}],"props":[]}
                """;
        String episode = """
                {"characters":[{"id":"c1","name":"林夏","prompt":"旧定妆"},
                                {"id":"c2","name":"路人","prompt":"群演"}],
                 "scenes":[],"props":[{"id":"p1","name":"雨伞"}]}
                """;
        Map<String, Object> merged = service.merge(global, episode);
        List<?> chars = (List<?>) merged.get("characters");
        assertEquals(2, chars.size());
        assertEquals("新定妆", ((Map<?, ?>) chars.get(0)).get("prompt"));
        assertEquals("c2", ((Map<?, ?>) chars.get(1)).get("id"));
        assertEquals(1, ((List<?>) merged.get("scenes")).size());
        assertEquals(1, ((List<?>) merged.get("props")).size());
    }

    @Test
    void mergesExtendedListsLikeCostumesAndVoices() {
        String global = """
                {"costumes":[{"id":"k1","name":"红裙"}],
                 "voices":[{"id":"v1","name":"林夏音色","voiceId":"zh_female_01"}]}
                """;
        String episode = """
                {"costumes":[{"id":"k1","name":"旧裙"},{"id":"k2","name":"校服"}]}
                """;
        Map<String, Object> merged = service.merge(global, episode);
        List<?> costumes = (List<?>) merged.get("costumes");
        assertEquals(2, costumes.size());
        assertEquals("红裙", ((Map<?, ?>) costumes.get(0)).get("name"));
        assertEquals(1, ((List<?>) merged.get("voices")).size());
    }

    @Test
    void matchesByNameWhenIdMissing() {
        String global = "[{\"name\":\"林夏\",\"prompt\":\"全局\"}]";
        String episode = "{\"characters\":[{\"name\":\"林夏\",\"prompt\":\"本集\"},{\"name\":\"路人\"}]}";
        Map<String, Object> merged = service.merge("{\"characters\":" + global + "}", episode);
        List<?> chars = (List<?>) merged.get("characters");
        assertEquals(2, chars.size());
        assertEquals("全局", ((Map<?, ?>) chars.get(0)).get("prompt"));
    }

    @Test
    void invalidJsonIsTreatedAsEmpty() {
        Map<String, Object> merged = service.merge("not json", "{\"characters\":[{\"id\":\"c1\"}]}");
        assertEquals(1, ((List<?>) merged.get("characters")).size());
        assertEquals(0, service.assetCount("oops"));
        assertTrue(service.mergeJson(null, "{}").contains("{}"));
    }
}
