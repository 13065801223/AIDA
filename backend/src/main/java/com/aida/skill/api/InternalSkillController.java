package com.aida.skill.api;

import com.aida.common.Result;
import com.aida.skill.service.SkillService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 技能的内部读取口（agent → backend）。
 *
 * <p>为什么不让后端直接把技能写到 agent 的磁盘：桌面版两者同机，server 版不同机。
 * 让 agent 按需来取（并自己落盘）只有一条代码路径，两种拓扑都能用——
 * 与 M3 的附件取文件是同一个思路（ADR-0004）。</p>
 */
@Tag(name = "内部-技能")
@RestController
@RequestMapping("/internal/v1/skills")
public class InternalSkillController {

    private final SkillService service;

    public InternalSkillController(SkillService service) {
        this.service = service;
    }

    @Operation(summary = "技能目录（只含 name/description）")
    @GetMapping
    public Result<List<Map<String, Object>>> catalog(@RequestParam String userId) {
        return Result.ok(service.catalog(userId));
    }

    @Operation(summary = "按 id 取全文")
    @GetMapping("/{id}")
    public Result<Map<String, Object>> detail(@PathVariable String id, @RequestParam String userId) {
        return Result.ok(service.full(userId, id));
    }

    @Operation(summary = "按名字取全文（load_skill 只认名字）")
    @GetMapping("/by-name/{name}")
    public Result<Map<String, Object>> byName(@PathVariable String name, @RequestParam String userId) {
        return Result.ok(service.fullByName(userId, name));
    }
}
