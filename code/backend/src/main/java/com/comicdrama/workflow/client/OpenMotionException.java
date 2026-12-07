package com.comicdrama.workflow.client;

/**
 * OpenMotion 调用异常（MCP 协议错误 / HTTP 错误 / 业务解析错误）。
 * 消息均为结构化可读文本，端点层直接透出给调用方，不抛裸堆栈。
 */
public class OpenMotionException extends RuntimeException {

    public OpenMotionException(String message) {
        super(message);
    }

    public OpenMotionException(String message, Throwable cause) {
        super(message, cause);
    }
}
