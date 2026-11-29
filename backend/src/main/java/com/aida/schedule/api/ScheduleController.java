package com.aida.schedule.api;

import com.aida.common.BizException;
import com.aida.common.ErrorCode;
import com.aida.common.Result;
import com.aida.rbac.PermissionCode;
import com.aida.schedule.service.ScheduleService;
import com.aida.schedule.store.ScheduledTaskEntity;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.security.core.Authentication;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 定时任务接口（M2 §4）。
 *
 * <p>"立即执行"是刻意保留的：cron 是否正确，用户没法靠读表达式确认，
 * 让他点一下看结果比解释十分钟更有效；同时也给 E2E 一个不依赖时钟的验证路径。</p>
 */
@Tag(name = "定时任务")
@RestController
@RequestMapping("/api/v1/schedules")
@PreAuthorize("hasAuthority('" + PermissionCode.SCHEDULE_READ + "')")
public class ScheduleController {

    private final ScheduleService scheduleService;

    public ScheduleController(ScheduleService scheduleService) {
        this.scheduleService = scheduleService;
    }

    @Operation(summary = "定时任务列表")
    @GetMapping
    public Result<List<Map<String, Object>>> list(@RequestParam(defaultValue = "100") int limit,
                                                  Authentication authentication) {
        String user = requireUser(authentication);
        List<Map<String, Object>> items = scheduleService.list(user, limit).stream()
                .map(scheduleService::view)
                .toList();
        return Result.ok(items);
    }

    @Operation(summary = "新建定时任务")
    @PostMapping

    @PreAuthorize("hasAuthority('" + PermissionCode.SCHEDULE_WRITE + "')")
    public Result<Map<String, Object>> create(@Valid @RequestBody ScheduleRequest request,
                                              Authentication authentication) {
        String user = requireUser(authentication);
        ScheduledTaskEntity entity = scheduleService.create(
                user, request.name(), request.cron(), request.prompt(), request.enabled());
        return Result.ok(scheduleService.view(entity));
    }

    @Operation(summary = "修改定时任务")
    @PutMapping("/{id}")

    @PreAuthorize("hasAuthority('" + PermissionCode.SCHEDULE_WRITE + "')")
    public Result<Map<String, Object>> update(@PathVariable String id,
                                              @Valid @RequestBody ScheduleRequest request,
                                              Authentication authentication) {
        String user = requireUser(authentication);
        ScheduledTaskEntity entity = scheduleService.update(
                id, user, request.name(), request.cron(), request.prompt(), request.enabled());
        return Result.ok(scheduleService.view(entity));
    }

    @Operation(summary = "删除定时任务（软删）")
    @DeleteMapping("/{id}")

    @PreAuthorize("hasAuthority('" + PermissionCode.SCHEDULE_WRITE + "')")
    public Result<Map<String, Object>> delete(@PathVariable String id, Authentication authentication) {
        String user = requireUser(authentication);
        scheduleService.delete(id, user, user);
        return Result.ok(Map.of("id", id, "deleted", true));
    }

    @Operation(summary = "启用/停用")
    @PostMapping("/{id}/toggle")

    @PreAuthorize("hasAuthority('" + PermissionCode.SCHEDULE_WRITE + "')")
    public Result<Map<String, Object>> toggle(@PathVariable String id,
                                              @RequestParam boolean enabled,
                                              Authentication authentication) {
        String user = requireUser(authentication);
        return Result.ok(scheduleService.view(scheduleService.toggle(id, user, enabled)));
    }

    @Operation(summary = "立即执行一次（不影响原有节奏）")
    @PostMapping("/{id}/run")

    @PreAuthorize("hasAuthority('" + PermissionCode.SCHEDULE_WRITE + "')")
    public Result<Map<String, Object>> run(@PathVariable String id, Authentication authentication) {
        String user = requireUser(authentication);
        String messageId = scheduleService.runNow(id, user);
        return Result.ok(Map.of("id", id, "taskMessageId", messageId));
    }

    @Operation(summary = "校验 cron 并预览未来触发时间")
    @PostMapping("/preview")
    public Result<Map<String, Object>> preview(@Valid @RequestBody CronPreviewRequest request) {
        return Result.ok(Map.of(
                "cron", request.cron().trim(),
                "next", scheduleService.preview(request.cron(), 3)));
    }

    private String requireUser(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()) {
            throw new BizException(ErrorCode.UNAUTHORIZED);
        }
        return String.valueOf(authentication.getName());
    }

    public record ScheduleRequest(
            @Size(max = 120) String name,
            @NotBlank @Size(max = 64) String cron,
            @NotBlank @Size(max = 8000) String prompt,
            Boolean enabled) {
    }

    public record CronPreviewRequest(@NotBlank @Size(max = 64) String cron) {
    }
}
