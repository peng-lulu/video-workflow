package com.comicdrama.workflow.client;

/**
 * OPENMOTION_PAT 未配置。
 * 端点层映射为结构化 503 {"error":"OPENMOTION_PAT not configured"}——这本身是验收标准之一。
 */
public class OpenMotionNotConfiguredException extends RuntimeException {

    public OpenMotionNotConfiguredException() {
        super("OPENMOTION_PAT not configured");
    }
}
