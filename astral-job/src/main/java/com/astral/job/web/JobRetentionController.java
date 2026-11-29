package com.astral.job.web;

import cn.dev33.satoken.stp.StpUtil;
import com.astral.common.annotation.RequiresPermission;
import com.astral.common.result.Result;
import com.astral.job.retention.JobRetentionHistoryService;
import com.astral.job.retention.JobRetentionLedgerService;
import com.astral.job.retention.JobRetentionService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Cleanup is queued as a registered job; preview never deletes rows or changes historical defaults. */
@RestController
@RequestMapping("/api/v1/admin/job/retention")
@RequiresPermission("admin:job:settings:edit")
public class JobRetentionController {
    private final JobRetentionService executions;
    private final JobRetentionLedgerService ledgers;
    private final JobRetentionHistoryService history;

    public JobRetentionController(
            JobRetentionService executions, JobRetentionLedgerService ledgers, JobRetentionHistoryService history) {
        this.executions = executions;
        this.ledgers = ledgers;
        this.history = history;
    }

    public record PreviewRequest(
            @NotBlank String phase,
            String afterExpiresAt,
            String afterId,
            @Min(1) @Max(1000) Integer limit) {}

    public record HistoryPreviewRequest(
            @NotNull @Size(min = 1, max = 1000) List<String> executionIds,
            @NotNull Map<String, Object> retention) {}

    public record RunRequest(@NotBlank @Size(max = 100) String requestId) {}

    @PostMapping("/preview")
    public Result<Map<String, Object>> preview(@RequestBody @Valid PreviewRequest request) {
        int limit = request.limit() == null ? 100 : request.limit();
        LocalDateTime after = request.afterExpiresAt() == null
                ? null
                : java.time.Instant.parse(request.afterExpiresAt())
                        .atOffset(ZoneOffset.UTC)
                        .toLocalDateTime();
        if ((after == null) != (request.afterId() == null))
            throw new IllegalArgumentException("Both cursor fields are required together");
        long id = request.afterId() == null ? 0 : Long.parseLong(request.afterId());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("phase", request.phase());
        if ("EXECUTIONS".equals(request.phase())) {
            var page = executions.previewExecutions(
                    after == null ? null : new JobRetentionService.Cursor(after, id), limit);
            result.put("scanned", page.scanned());
            result.put("eligible", page.eligible());
            result.put("protected", page.protectedCount());
            result.put("failed", page.failed());
            result.put("hasMore", page.hasMore());
            result.put("earliestCutoff", utc(page.earliestCutoff()));
            result.put(
                    "nextCursor",
                    page.nextCursor() == null
                            ? null
                            : cursor(
                                    page.nextCursor().expiresAt(),
                                    page.nextCursor().id()));
        } else {
            var page = ledgers.page(
                    request.phase(),
                    after == null ? null : new JobRetentionLedgerService.Cursor(after, id),
                    limit,
                    true,
                    () -> {});
            result.put("scanned", page.scanned());
            result.put("eligible", page.deleted());
            result.put("protected", page.protectedCount());
            result.put("failed", page.failed());
            result.put("hasMore", page.hasMore());
            result.put(
                    "nextCursor",
                    page.nextCursor() == null
                            ? null
                            : cursor(
                                    page.nextCursor().expiresAt(),
                                    page.nextCursor().id()));
        }
        return Result.success(result);
    }

    @PostMapping("/executions")
    public Result<JobRetentionHistoryService.Planned> run(@RequestBody @Valid RunRequest request) {
        return Result.success(history.enqueueCleanup(request.requestId(), StpUtil.getLoginIdAsLong()));
    }

    @PostMapping("/history/preview")
    public Result<Map<String, Object>> previewHistory(@RequestBody @Valid HistoryPreviewRequest request) {
        var preview = history.preview(request.executionIds(), request.retention());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("executionIds", preview.executionIds());
        result.put("retention", preview.retention());
        result.put("affected", preview.affected());
        result.put("protected", preview.protectedCount());
        result.put("missing", preview.missing());
        result.put("earliestCutoff", utc(preview.earliestCutoff()));
        result.put("contentHash", preview.contentHash());
        return Result.success(result);
    }

    @PostMapping("/history/executions")
    public Result<JobRetentionHistoryService.Planned> applyHistory(
            @RequestBody JobRetentionHistoryService.Apply request) {
        return Result.success(history.apply(request, StpUtil.getLoginIdAsLong()));
    }

    private static Map<String, String> cursor(LocalDateTime time, long id) {
        return Map.of("expiresAt", utc(time), "id", Long.toString(id));
    }

    private static String utc(LocalDateTime time) {
        return time == null ? null : time.toInstant(ZoneOffset.UTC).toString();
    }
}
