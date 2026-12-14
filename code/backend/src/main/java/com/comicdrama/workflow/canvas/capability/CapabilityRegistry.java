package com.comicdrama.workflow.canvas.capability;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 能力注册表：节点类型的唯一真源。
 *
 * <p>照 BeefTV backend/internal/canvas/capability/registry.go（Resolve / List / Types /
 * ValidateReferenceConnection / MaxReferenceInputCount）。我们这版先做最核心的：
 * 查描述符、按输入 kind 校验引用、给引用预算。
 */
public class CapabilityRegistry {

    private final Map<String, CapabilityDescriptor> byType = new LinkedHashMap<>();

    public CapabilityRegistry(List<CapabilityDescriptor> descriptors) {
        for (CapabilityDescriptor d : descriptors) byType.put(d.type(), d);
    }

    public Optional<CapabilityDescriptor> resolve(String type) {
        return Optional.ofNullable(byType.get(type));
    }

    public CapabilityDescriptor require(String type) {
        CapabilityDescriptor d = byType.get(type);
        if (d == null) throw new IllegalArgumentException("未知节点类型: " + type);
        return d;
    }

    public List<CapabilityDescriptor> list() {
        return new ArrayList<>(byType.values());
    }

    public List<String> types() {
        return new ArrayList<>(byType.keySet());
    }

    /** 引用预算：目标节点能接受几张参考图；未声明按 4 张。 */
    public int maxReferenceInputs(String type) {
        CapabilityDescriptor d = byType.get(type);
        if (d == null) return 4;
        return d.maxReferenceInputs();
    }

    /** 输入 kind 校验：源节点的输出种类能否喂给目标节点。 */
    public String validateConnection(String fromType, String fromOutputKind,
                                    String toType, String toInputKind) {
        CapabilityDescriptor from = byType.get(fromType);
        CapabilityDescriptor to = byType.get(toType);
        if (from == null) return "未知源节点类型: " + fromType;
        if (to == null) return "未知目标节点类型: " + toType;
        if (!from.outputKinds().contains(fromOutputKind)) {
            return fromType + " 没有 " + fromOutputKind + " 输出";
        }
        if (!to.accepts(toInputKind)) {
            return toType + " 不接受 " + toInputKind + " 输入（接受 " + String.join("/", to.inputKinds()) + "）";
        }
        return null;
    }

    /** 给前端 /schema 用的紧凑视图。 */
    public Map<String, Object> toSchema() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("version", "1");
        List<Map<String, Object>> list = new ArrayList<>();
        for (CapabilityDescriptor d : byType.values()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("type", d.type());
            m.put("version", d.version());
            m.put("label", d.label());
            m.put("purpose", d.purpose());
            m.put("inputKinds", d.inputKinds());
            m.put("outputKinds", d.outputKinds());
            m.put("maxReferenceInputs", d.maxReferenceInputs());
            m.put("outputBudgetChars", d.outputBudgetChars());
            m.put("artifactPath", d.artifactPath());
            m.put("executorKey", d.executorKey());
            m.put("defaultSize", d.defaultSize());
            m.put("params", d.params());
            list.add(m);
        }
        out.put("capabilities", list);
        return out;
    }
}
