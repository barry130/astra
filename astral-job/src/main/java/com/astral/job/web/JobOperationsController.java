package com.astral.job.web;

import cn.dev33.satoken.stp.StpUtil;
import com.astral.common.annotation.RequiresPermission;
import com.astral.common.result.Result;
import com.astral.job.operations.JobOperationsService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Administrative transport delegates every mutation and namespace check to public operations services. */
@RestController
@RequestMapping("/api/v1/admin/job")
public class JobOperationsController {
    private final JobOperationsService operations;

    public JobOperationsController(JobOperationsService operations) {
        this.operations = operations;
    }

    public record PageFilter(
            @Min(1) Integer pageNum,
            @Min(1) @Max(100) Integer pageSize,
            @Size(max = 64) String ownerNamespace,
            @Size(max = 32) String state,
            @Size(max = 16) String kind,
            @Size(max = 64) String eventId,
            @Size(max = 64) String action,
            @Min(1) Long definitionId) {
        public PageFilter {
            pageNum = pageNum == null ? 1 : pageNum;
            pageSize = pageSize == null ? 20 : pageSize;
        }

        JobOperationsService.Query query() {
            return new JobOperationsService.Query(
                    pageNum, pageSize, ownerNamespace, state, kind, eventId, action, definitionId);
        }
    }

    public record ResetRequest(
            @NotBlank @Size(max = 128) String requestId,
            @NotNull @Min(1) Integer expectedVersion,
            @NotBlank @Size(max = 1000) String reason) {}

    public record ReplayRequest(
            @NotBlank @Size(max = 128) String requestId,
            @NotNull @Min(1) Integer expectedVersion,
            @NotBlank @Size(max = 1000) String reason) {}

    @GetMapping("/overview")
    @RequiresPermission("admin:job:monitor:view")
    public Result<JobOperationsService.Overview> overview() {
        return Result.success(operations.overview());
    }

    @GetMapping("/nodes")
    @RequiresPermission("admin:job:monitor:view")
    public Result<List<JobOperationsService.NodeView>> nodes() {
        return Result.success(operations.nodes());
    }

    @GetMapping("/circuits")
    @RequiresPermission("admin:job:circuit:view")
    public Result<JobOperationsService.Page<JobOperationsService.CircuitView>> circuits(
            @Valid @ModelAttribute PageFilter filters) {
        return Result.success(operations.circuits(filters.query()));
    }

    @PostMapping("/circuits/{id}/reset")
    @RequiresPermission("admin:job:circuit:edit")
    public Result<Map<String, Object>> reset(@PathVariable long id, @Valid @RequestBody ResetRequest body) {
        return Result.success(operations.resetCircuit(
                id,
                new JobOperationsService.Reset(body.requestId(), body.expectedVersion(), body.reason()),
                StpUtil.getLoginIdAsLong()));
    }

    @GetMapping("/audit-events")
    @RequiresPermission("admin:job:audit:view")
    public Result<JobOperationsService.Page<JobOperationsService.AuditView>> auditEvents(
            @Valid @ModelAttribute PageFilter filters) {
        return Result.success(operations.auditEvents(filters.query()));
    }

    @GetMapping("/event-deliveries")
    @RequiresPermission("admin:job:monitor:view")
    public Result<JobOperationsService.Page<JobOperationsService.DeliveryView>> eventDeliveries(
            @Valid @ModelAttribute PageFilter filters) {
        return Result.success(operations.eventDeliveries(filters.query()));
    }

    @PostMapping("/event-deliveries/{id}/replay")
    @RequiresPermission("admin:job:notification:replay")
    public Result<Map<String, Object>> replay(@PathVariable long id, @Valid @RequestBody ReplayRequest body) {
        return Result.success(operations.replayDelivery(
                id, body.requestId(), body.expectedVersion(), body.reason(), StpUtil.getLoginIdAsLong()));
    }
}
