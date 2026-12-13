package com.comicdrama.workflow.service.executor;

import com.comicdrama.workflow.dto.SkillManifest;
import com.comicdrama.workflow.dto.SkillRun;
import com.comicdrama.workflow.service.SkillNotImplementedException;

import java.util.Map;

/**
 * 执行器骨架：MVP 未实现的类型统一抛结构化 501，而不是返回 500 裸堆栈。
 */
public abstract class NotImplementedSkillExecutor implements SkillExecutor {

    private final String type;
    private final String label;

    protected NotImplementedSkillExecutor(String type, String label) {
        this.type = type;
        this.label = label;
    }

    @Override
    public String type() {
        return type;
    }

    @Override
    public Map<String, Object> execute(SkillManifest manifest, Map<String, Object> params, SkillRun run) {
        throw new SkillNotImplementedException(type,
                label + "执行器 MVP 未实现（已实现：文本 text / 图像 image / 动效模板 template）");
    }
}
