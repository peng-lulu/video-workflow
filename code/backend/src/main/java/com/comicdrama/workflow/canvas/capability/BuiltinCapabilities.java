package com.comicdrama.workflow.canvas.capability;

import java.util.List;
import java.util.Map;

/**
 * 内置节点描述符（对齐现有 CanvasGraphService 的行为，但把声明收成一处）。
 *
 * <p>executorKey 与 CanvasGraphService.runXxx 一一对应；switch 随后改成查表。
 * maxReferenceInputs 是 2026-12-14 实测定的预算（豆包生图 >8 张必 180s 超时）。
 */
public final class BuiltinCapabilities {

    private BuiltinCapabilities() {
    }

    public static CapabilityRegistry registry() {
        return new CapabilityRegistry(List.of(
                new CapabilityDescriptor("text", "1", "剧情",
                        "故事源头：写一句话剧情或长剧本，连到资产台账/分镜。",
                        List.of(), List.of("story"), 0, 4000,
                        "data.outputs", "text", new int[]{268, 160},
                        Map.of("story", "剧情文本")),

                new CapabilityDescriptor("cast", "2", "资产台账",
                        "全局资产台账：人物/场景/道具/服化道/音色，带资产图，供下游注入参考图。",
                        List.of("story"), List.of("cast"), 8, 8000,
                        "data.outputs", "cast", new int[]{268, 220},
                        Map.of("style", "画风")),

                new CapabilityDescriptor("director", "1", "导演",
                        "历史类型名，执行器与「分镜」相同（老李 director 方法论）。",
                        List.of("story", "cast"), List.of("shots"), 8, 8000,
                        "data.outputs", "director", new int[]{268, 200},
                        Map.of("duration", "总时长", "maxShots", "镜数上限", "minShots", "镜数下限")),

                new CapabilityDescriptor("storyboard", "2", "分镜",
                        "吃剧情 + 资产台账 → 老李 director 出镜列表（景别/时长/画面描述/台账引用）。",
                        List.of("story", "cast"), List.of("shots"), 8, 16000,
                        "data.outputs", "storyboard", new int[]{268, 220},
                        Map.of("duration", "总时长", "maxShots", "镜数上限", "minShots", "镜数下限",
                                "style", "画风", "aspect", "画幅", "audio", "是否含音轨")),

                new CapabilityDescriptor("board", "1", "板图",
                        "多格板图：把上游分镜每镜画成一张故事板图（统一画风），作视频参考。",
                        List.of("shots", "cast"), List.of("board"), 6, 4000,
                        "data.outputs", "board", new int[]{268, 200},
                        Map.of("note", "板图补充要求")),

                new CapabilityDescriptor("preview", "1", "预演",
                        "智能预演：低清帧图 + 12fps 短片段，先验证分镜再出高清。",
                        List.of("shots", "cast"), List.of("preview"), 6, 4000,
                        "data.outputs", "preview", new int[]{268, 200},
                        Map.of("maxShots", "最多镜头")),

                new CapabilityDescriptor("keyframe", "2", "帧图",
                        "补首帧：本镜提示词 + 资产参考图 + 台账锁 → 关键帧图，是视频的首帧输入。",
                        List.of("shot", "cast", "prompt", "image"), List.of("image", "prompt"), 8, 4000,
                        "data.outputs", "keyframe", new int[]{268, 220},
                        Map.of("size", "尺寸", "model", "生图模型", "preview", "低清预演",
                                "ageVariant", "年龄变体", "dryRun", "只组装不生图")),

                new CapabilityDescriptor("video", "2", "视频",
                        "首帧图 + 提示词 + 资产参考图 + 板图 → 视频片段（≤10s 档）。",
                        List.of("firstFrame", "shot", "cast", "prompt", "board", "image"),
                        List.of("video"), 4, 4000,
                        "data.outputs", "video", new int[]{268, 220},
                        Map.of("duration", "时长", "model", "视频模型", "size", "尺寸",
                                "ageVariant", "年龄变体", "preview", "低清预演")),

                new CapabilityDescriptor("render", "1", "成片",
                        "按时间线顺序拼接片段 + 字幕烧入 + BGM + 配音，输出成片。",
                        List.of("clips"), List.of("film"), 0, 4000,
                        "data.outputs", "render", new int[]{268, 200},
                        Map.of("subtitles", "字幕", "tts", "配音", "bgm", "BGM 路径", "bgmVolume", "BGM 音量")),

                new CapabilityDescriptor("skill", "1", "Skill",
                        "调用 Skill 中心的能力（文本/图像执行器），产物作为下游输入。",
                        List.of("story", "prompt", "image", "cast"), List.of("story", "prompt", "image"), 4, 8000,
                        "data.outputs", "skill", new int[]{268, 220},
                        Map.of("skillId", "Skill", "params", "参数")),

                new CapabilityDescriptor("image", "2", "图像",
                        "独立图像节点：一张资产图/帧图/板图 = 一个节点，可连到帧图/视频/Skill 作参考。",
                        List.of("cast"), List.of("pic"), 8, 2000,
                        "data.outputs", "image", new int[]{268, 220},
                        Map.of("url", "图片地址"))
        ));
    }
}
