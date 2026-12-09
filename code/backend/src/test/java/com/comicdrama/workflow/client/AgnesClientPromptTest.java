package com.comicdrama.workflow.client;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.comicdrama.workflow.service.PromptTemplateService;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class AgnesClientPromptTest {

    @Test
    void buildKeyframePromptText_shouldIncludeSegmentsActionAndDialogue() {
        ObjectMapper objectMapper = new ObjectMapper();
        AgnesClient client = new AgnesClient(null, objectMapper, null, new PromptTemplateService());

        String shotJson = "{" +
                "\"segments\": [" +
                "  {" +
                "    \"time\": \"0-1\"," +
                "    \"frame\": \"特写镜头\"," +
                "    \"action\": \"张口说'你好'并指向前方\"," +
                "    \"dialogue\": \"你好！\"," +
                "    \"lighting\": \"侧逆光，冷色\"" +
                "  }" +
                "]" +
                "}";

        String prompt = client.buildKeyframePromptText(shotJson, "[]", null, null);

        assertNotNull(prompt);
        assertFalse(prompt.isBlank());

        // 关键要求：只测试 prompt 拼装，不调用外部 AI
        assertTrue(prompt.contains("张口说'你好'并指向前方"), "prompt 应包含 segments[].action 的关键字符串");
        assertTrue(prompt.contains("你好！"), "prompt 应包含 segments[].dialogue 的关键字符串");
    }
}
