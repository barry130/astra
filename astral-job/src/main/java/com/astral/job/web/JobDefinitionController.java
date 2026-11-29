package com.astral.job.web;

import cn.dev33.satoken.stp.StpUtil;
import com.astral.common.annotation.RequiresPermission;
import com.astral.common.result.Result;
import com.astral.job.api.JobHandlerRegistry;
import com.astral.job.config.JobPolicyRules;
import com.astral.job.config.JobSettingsService;
import com.astral.job.definition.JobDefinitionService;
import com.astral.job.execution.JobExecutionKernel;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Administrative transport only; mutations and owner checks reside in the shared public services. */
@RestController
@RequestMapping("/api/v1/admin/job")
public class JobDefinitionController {
    private final JobDefinitionService definitions;
    private final JobSettingsService settings;
    private final JobHandlerRegistry handlers;
    private final JobExecutionKernel executions;

    public JobDefinitionController(
            JobDefinitionService definitions,
            JobSettingsService settings,
            JobHandlerRegistry handlers,
            JobExecutionKernel executions) {
        this.definitions = definitions;
        this.settings = settings;
        this.handlers = handlers;
        this.executions = executions;
    }

    @GetMapping("/handlers")
    @RequiresPermission("admin:job:definition:view")
    public Result<List<Map<String, Object>>> handlers() {
        List<Map<String, Object>> result = handlers.describe().entrySet().stream()
                .map(entry -> {
                    Map<String, Object> row = new LinkedHashMap<>(JobPolicyRules.object(entry.getValue()));
                    row.put("handlerType", entry.getKey());
                    row.put("available", true);
                    row.put("displayName", handlers.require(entry.getKey()).displayName());
                    return row;
                })
                .toList();
        return Result.success(result);
    }

    @GetMapping("/definitions")
    @RequiresPermission("admin:job:definition:view")
    public Result<JobDefinitionService.Page> page(
            @RequestParam(defaultValue = "1") int pageNum,
            @RequestParam(defaultValue = "20") int pageSize,
            @RequestParam(required = false) String ownerNamespace,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String handlerType) {
        return Result.success(definitions.page(pageNum, pageSize, ownerNamespace, status, handlerType));
    }

    @GetMapping("/definitions/{id}")
    @RequiresPermission("admin:job:definition:view")
    public Result<Map<String, Object>> get(@PathVariable long id) {
        return Result.success(definitions.get(id));
    }

    public record CreateDefinition(
            @NotBlank @Size(max = 96) String jobCode,
            @NotBlank @Size(max = 128) String name,
            @Size(max = 64) String ownerNamespace,
            @NotBlank @Size(max = 64) String handlerType,
            @Size(max = 1000) String description,
            Map<String, Object> parameters,
            Map<String, Object> policy,
            @Min(0) @Max(9) Integer priority,
            @Min(1) @Max(1024) Integer maxParallel,
            @Size(max = 32) String concurrencyPolicy) {
        Map<String, Object> fields() {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("jobCode", jobCode);
            body.put("name", name);
            body.put("handlerType", handlerType);
            if (ownerNamespace != null) body.put("ownerNamespace", ownerNamespace);
            body.put("description", description);
            body.put("parameters", parameters);
            body.put("policy", policy);
            if (priority != null) body.put("priority", priority);
            if (maxParallel != null) body.put("maxParallel", maxParallel);
            if (concurrencyPolicy != null) body.put("concurrencyPolicy", concurrencyPolicy);
            return body;
        }
    }

    public record SaveDefinition(
            @NotNull @Min(1) Integer expectedVersion,
            @NotBlank @Size(max = 128) String name,
            @Size(max = 96) String jobCode,
            @Size(max = 64) String ownerNamespace,
            @Size(max = 64) String handlerType,
            @Size(max = 1000) String description,
            Map<String, Object> parameters,
            Map<String, Object> policy,
            @NotNull @Min(0) @Max(9) Integer priority,
            @NotNull @Min(1) @Max(1024) Integer maxParallel,
            @NotBlank @Size(max = 32) String concurrencyPolicy) {
        Map<String, Object> fields() {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("expectedVersion", expectedVersion);
            body.put("name", name);
            if (jobCode != null) body.put("jobCode", jobCode);
            if (ownerNamespace != null) body.put("ownerNamespace", ownerNamespace);
            if (handlerType != null) body.put("handlerType", handlerType);
            body.put("description", description);
            body.put("parameters", parameters);
            body.put("policy", policy);
            body.put("priority", priority);
            body.put("maxParallel", maxParallel);
            body.put("concurrencyPolicy", concurrencyPolicy);
            return body;
        }
    }

    @PostMapping("/definitions")
    @RequiresPermission("admin:job:definition:edit")
    public Result<Map<String, Object>> create(@Valid @RequestBody CreateDefinition body) {
        return Result.success(definitions.create(body.fields(), StpUtil.getLoginIdAsLong()));
    }

    @PutMapping("/definitions/{id}")
    @RequiresPermission("admin:job:definition:edit")
    public Result<Map<String, Object>> put(@PathVariable long id, @Valid @RequestBody SaveDefinition body) {
        return Result.success(definitions.save(id, body.fields(), true, StpUtil.getLoginIdAsLong()));
    }

    @PatchMapping("/definitions/{id}")
    @RequiresPermission("admin:job:definition:edit")
    public Result<Map<String, Object>> patch(@PathVariable long id, @RequestBody Map<String, Object> body) {
        return Result.success(definitions.save(id, body, false, StpUtil.getLoginIdAsLong()));
    }

    public record Transition(@NotNull @Min(1) Integer expectedVersion) {}

    @PostMapping("/definitions/{id}/{action:enable|pause|resume|archive}")
    @RequiresPermission("admin:job:definition:edit")
    public Result<Map<String, Object>> transition(
            @PathVariable long id, @PathVariable String action, @Valid @RequestBody Transition body) {
        definitions.transitionOwned(
                id, body.expectedVersion(), action.toUpperCase(java.util.Locale.ROOT), StpUtil.getLoginIdAsLong());
        return Result.success(definitions.get(id));
    }

    public record Manual(
            @NotNull @Size(min = 1, max = 128) String requestId,
            @NotNull @Min(1) Integer expectedVersion,
            Map<String, Object> parameters,
            Map<String, Object> policy,
            @Size(max = 1000) String reason) {}

    @PostMapping("/definitions/{id}/executions")
    @RequiresPermission("admin:job:execution:execute")
    public Result<JobExecutionKernel.Receipt> enqueue(@PathVariable long id, @Valid @RequestBody Manual body) {
        return Result.success(executions.enqueue(
                id,
                new JobExecutionKernel.ManualRequest(
                        body.requestId(), body.expectedVersion(), body.parameters(), body.policy(), body.reason())));
    }

    @GetMapping("/settings")
    @RequiresPermission("admin:job:config:view")
    public Result<Map<String, Object>> settings() {
        return Result.success(settings.current().document());
    }

    public record SettingsSave(
            @NotNull @Min(1) Integer expectedVersion,
            @NotNull Map<String, Object> retry,
            @NotNull Map<String, Object> timeout,
            @NotNull Map<String, Object> circuit,
            @NotNull Map<String, Object> retention,
            @NotNull Map<String, Object> notification,
            @NotNull Map<String, Object> engine) {}

    @PutMapping("/settings")
    @RequiresPermission("admin:job:config:edit")
    public Result<Map<String, Object>> saveSettings(@Valid @RequestBody SettingsSave body) {
        return Result.success(settings.save(
                        body.expectedVersion(),
                        Map.of(
                                "retry",
                                body.retry(),
                                "timeout",
                                body.timeout(),
                                "circuit",
                                body.circuit(),
                                "retention",
                                body.retention(),
                                "notification",
                                body.notification(),
                                "engine",
                                body.engine()),
                        StpUtil.getLoginIdAsLong())
                .document());
    }
}
