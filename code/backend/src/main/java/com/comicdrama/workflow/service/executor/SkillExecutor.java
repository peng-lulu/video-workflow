package com.comicdrama.workflow.service.executor;

import com.comicdrama.workflow.dto.SkillManifest;
import com.comicdrama.workflow.dto.SkillRun;

import java.util.Map;

/**
 * Skill 执行器：按 manifest.executor.type 分发。
 *
 * 六种执行器：text（文本）/ image（图像）/ video（视频）/ audio（音频）/
 * template（动效模板）/ qa（质检），全部已实现。
 */
public interface SkillExecutor {

    /** 执行器类型，与 SkillManifest.executor.type 对应。 */
    String type();

    /**
     * 执行一次 skill。
     *
     * @param manifest 清单（参数/产物/执行器声明）
     * @param params   已填充默认值并校验过的参数
     * @param run      本次运行记录（可写产物目录等）
     * @return 产物 Map（键与 manifest.outputs.name 对应）
     */
    Map<String, Object> execute(SkillManifest manifest, Map<String, Object> params, SkillRun run) throws Exception;
}
