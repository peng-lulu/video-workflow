package com.comicdrama.workflow.client;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.comicdrama.workflow.service.PromptTemplateService;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class AgnesClientPromptTest {

    /**
     * P1-1 服化道：资产提取提示词必须要求模型输出 costumes 数组，
     * 且明确「穿戴物不进 props、整套装扮进 costumes」，否则前端服化道永远空。
     */
    @Test
    void buildAssetExtractionPrompt_shouldAskForCostumesArray() {
        ObjectMapper objectMapper = new ObjectMapper();
        AgnesClient client = new AgnesClient(null, objectMapper, null, new PromptTemplateService());

        String prompt = client.buildAssetExtractionPrompt("陈默披着黑色斗篷站在教堂门口。", "电影感");

        assertTrue(prompt.contains("\"costumes\":["), "JSON 结构里必须有 costumes 数组，实际片段：" +
                prompt.substring(Math.max(0, prompt.indexOf("【JSON 结构】")), Math.min(prompt.length(),
                        prompt.indexOf("【JSON 结构】") + 200)));
        assertTrue(prompt.contains("【四、costumes"), "必须有一节 costumes 字段说明");
        assertTrue(prompt.contains("wearer"), "costumes 必须带 wearer（谁穿）字段");
        assertTrue(prompt.contains("归 costumes 数组"), "G7 必须把整套装扮指到 costumes，而不是只归 characters");
    }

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
