package com.astral.job.web;

import cn.dev33.satoken.stp.StpUtil;
import com.astral.common.annotation.RequiresPermission;
import com.astral.common.result.Result;
import com.astral.job.execution.JobExecutionAdminService;
import com.astral.job.execution.JobExecutionKernel;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/admin/job")
public class JobExecutionController {
    private final JobExecutionAdminService service;

    public JobExecutionController(JobExecutionAdminService service) {
        this.service = service;
    }

    @GetMapping("/executions")
    @RequiresPermission("admin:job:execution:view")
    public Result<JobExecutionAdminService.Page> page(
            @RequestParam(defaultValue = "1") int pageNum,
            @RequestParam(defaultValue = "20") int pageSize,
            @RequestParam(required = false) Long definitionId,
            @RequestParam(required = false) String ownerNamespace,
            @RequestParam(required = false) String state) {
        return Result.success(service.page(pageNum, pageSize, definitionId, ownerNamespace, state, false));
    }

    @GetMapping("/queue")
    @RequiresPermission("admin:job:monitor:view")
    public Result<JobExecutionAdminService.Page> queue(
            @RequestParam(defaultValue = "1") int pageNum,
            @RequestParam(defaultValue = "20") int pageSize,
            @RequestParam(required = false) Long definitionId,
            @RequestParam(required = false) String ownerNamespace,
            @RequestParam(required = false) String state) {
        return Result.success(service.page(pageNum, pageSize, definitionId, ownerNamespace, state, true));
    }

    @GetMapping("/executions/{id}")
    @RequiresPermission("admin:job:execution:view")
    public Result<Map<String, Object>> get(@PathVariable long id) {
        return Result.success(service.get(id));
    }

    @GetMapping("/executions/{id}/attempts")
    @RequiresPermission("admin:job:execution:view")
    public Result<List<Map<String, Object>>> attempts(@PathVariable long id) {
        return Result.success(service.attempts(id));
    }

    @GetMapping("/executions/{id}/logs")
    @RequiresPermission("admin:job:execution:view")
    public Result<Map<String, Object>> logs(
            @PathVariable long id, @RequestParam(defaultValue = "0") long afterSequence) {
        return Result.success(service.logs(id, afterSequence));
    }

    public record Command(
            @NotBlank @Size(max = 128) String requestId,
            @NotNull @Min(1) Integer expectedVersion,
            @Size(max = 1000) String reason) {
        JobExecutionAdminService.Command value() {
            return new JobExecutionAdminService.Command(requestId, expectedVersion, reason);
        }
    }

    public record Retry(
            @NotBlank @Size(max = 128) String requestId,
            @NotNull @Min(1) Integer expectedVersion,
            @Size(max = 16) String snapshotMode,
            @Size(max = 1000) String reason) {}

    @PostMapping("/executions/{id}/retry")
    @RequiresPermission("admin:job:execution:execute")
    public Result<JobExecutionKernel.Receipt> retry(@PathVariable long id, @Valid @RequestBody Retry body) {
        return Result.success(service.retry(
                id,
                new JobExecutionAdminService.Command(body.requestId(), body.expectedVersion(), body.reason()),
                StpUtil.getLoginIdAsLong(),
                body.snapshotMode()));
    }

    @PostMapping("/executions/{id}/cancel")
    @RequiresPermission("admin:job:execution:cancel")
    public Result<Map<String, Object>> cancel(@PathVariable long id, @Valid @RequestBody Command body) {
        return Result.success(service.cancel(id, body.value(), StpUtil.getLoginIdAsLong()));
    }

    @PostMapping("/executions/{id}/reconcile")
    @RequiresPermission("admin:job:execution:reconcile")
    public Result<Map<String, Object>> reconcile(@PathVariable long id, @Valid @RequestBody Command body) {
        return Result.success(service.reconcile(id, body.value(), StpUtil.getLoginIdAsLong()));
    }

    public record Resolution(
            @NotBlank @Size(max = 128) String requestId,
            @NotNull @Min(1) Integer expectedVersion,
            @NotBlank @Size(max = 32) String resolution,
            @NotBlank @Size(max = 128) String stopProof,
            @NotEmpty @Size(max = 20) List<@NotBlank @Size(max = 192) String> evidenceRefs,
            @NotBlank @Size(max = 1000) String reason) {}

    @PostMapping("/executions/{id}/resolve")
    @RequiresPermission("admin:job:execution:reconcile")
    public Result<Map<String, Object>> resolve(@PathVariable long id, @Valid @RequestBody Resolution body) {
        return Result.success(service.resolve(
                id,
                new JobExecutionAdminService.Command(body.requestId(), body.expectedVersion(), body.reason()),
                StpUtil.getLoginIdAsLong(),
                body.resolution(),
                body.stopProof(),
                body.evidenceRefs()));
    }
}
