package com.comicdrama.workflow.canvas.capability;

import java.util.List;
import java.util.Map;

/**
 * 画布节点能力描述符（照 BeefTV backend/internal/canvas/capability/descriptor.go 的结构）。
 *
 * <p>为什么要有这个：节点类型的能力（能接什么、输出什么、引用预算、产物落哪）原本散落在
 * CanvasGraphService 的 switch、三张 handle 表和前端四份硬编码里，加一个节点要改七八处，
 * 迟早出「后端写了、前端读不到」这类病。描述符把这些声明收成一处，执行器查表。
 *
 * @param type               节点类型（text/cast/storyboard/board/preview/keyframe/video/render/skill/image/director）
 * @param version            描述符版本（结构变更时升）
 * @param label              中文名
 * @param purpose            一句话说明它干什么
 * @param inputKinds         接受的输入种类（text/image/shot/shots/cast/prompt/board/firstFrame/film/clips）
 * @param outputKinds        输出的产物种类
 * @param maxReferenceInputs 资产引用预算（参考图张数上限；0=不接受引用）
 * @param outputBudgetChars  生成输出预算（字符数；超了要分段产出）
 * @param artifactPath       产物落库路径（相对 node，如 "data.outputs"）——存取只有这一条路
 * @param executorKey        执行器实现 key（CanvasGraphService 按它分发，不再 switch 类型）
 * @param defaultSize        默认尺寸（宽/高）
 * @param params             该类型支持的参数键（前端表单据此渲染）
 */
public record CapabilityDescriptor(
        String type,
        String version,
        String label,
        String purpose,
        List<String> inputKinds,
        List<String> outputKinds,
        int maxReferenceInputs,
        int outputBudgetChars,
        String artifactPath,
        String executorKey,
        int[] defaultSize,
        Map<String, String> params) {

    public CapabilityDescriptor {
        inputKinds = inputKinds == null ? List.of() : List.copyOf(inputKinds);
        outputKinds = outputKinds == null ? List.of() : List.copyOf(outputKinds);
        params = params == null ? Map.of() : Map.copyOf(params);
    }

    public boolean accepts(String inputKind) {
        return inputKinds.contains(inputKind);
    }
}
