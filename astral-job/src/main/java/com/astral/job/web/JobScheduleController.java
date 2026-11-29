package com.astral.job.web;

import cn.dev33.satoken.stp.StpUtil;
import com.astral.common.annotation.RequiresPermission;
import com.astral.common.result.Result;
import com.astral.job.schedule.JobScheduleCommandService;
import com.astral.job.schedule.JobScheduleService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/admin/job")
public class JobScheduleController {
    private final JobScheduleService schedules;
    private final JobScheduleCommandService commands;

    public JobScheduleController(JobScheduleService schedules, JobScheduleCommandService commands) {
        this.schedules = schedules;
        this.commands = commands;
    }

    public record TriggerInput(
            Integer expectedVersion,
            Integer expectedDefinitionVersion,
            @NotBlank @Size(max = 128) String name,
            @NotBlank @Size(max = 32) String type,
            @Size(max = 24) String status,
            @NotBlank @Size(max = 64) String timezone,
            @Size(max = 256) String expression,
            Integer intervalSeconds,
            String anchorAt,
            String windowStart,
            String windowEnd,
            String fireAt,
            String upstreamDefinitionId,
            String onOutcome,
            String calendarId,
            String startAt,
            String endAt,
            String misfirePolicy,
            @Min(0) @Max(86400) Integer misfireGraceSeconds,
            @Min(1) @Max(1000) Integer catchUpLimit,
            @Min(1) @Max(2592000) Integer catchUpAgeSeconds,
            @Min(0) @Max(300) Integer jitterSeconds,
            @Min(1) @Max(10) Integer count) {
        Map<String, Object> values() {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("name", name);
            result.put("type", type);
            result.put("timezone", timezone);
            if (expectedVersion != null) result.put("expectedVersion", expectedVersion);
            if (expectedDefinitionVersion != null) result.put("expectedDefinitionVersion", expectedDefinitionVersion);
            result.put("status", status);
            result.put("expression", expression);
            result.put("intervalSeconds", intervalSeconds);
            result.put("anchorAt", anchorAt);
            result.put("windowStart", windowStart);
            result.put("windowEnd", windowEnd);
            result.put("fireAt", fireAt);
            result.put("upstreamDefinitionId", upstreamDefinitionId);
            result.put("onOutcome", onOutcome);
            result.put("calendarId", calendarId);
            result.put("startAt", startAt);
            result.put("endAt", endAt);
            result.put("misfirePolicy", misfirePolicy);
            result.put("misfireGraceSeconds", misfireGraceSeconds);
            result.put("catchUpLimit", catchUpLimit);
            result.put("catchUpAgeSeconds", catchUpAgeSeconds);
            result.put("jitterSeconds", jitterSeconds);
            return result;
        }
    }

    @GetMapping("/definitions/{id}/triggers")
    @RequiresPermission("admin:job:trigger:view")
    public Result<List<Map<String, Object>>> triggers(@PathVariable long id) {
        return Result.success(schedules.listTriggers(id));
    }

    @PostMapping("/definitions/{id}/triggers")
    @RequiresPermission("admin:job:trigger:edit")
    public Result<Map<String, Object>> create(@PathVariable long id, @Valid @RequestBody TriggerInput body) {
        return Result.success(schedules.saveTrigger(id, null, body.values(), StpUtil.getLoginIdAsLong()));
    }

    @PutMapping("/triggers/{id}")
    @RequiresPermission("admin:job:trigger:edit")
    public Result<Map<String, Object>> save(@PathVariable long id, @Valid @RequestBody TriggerInput body) {
        return Result.success(schedules.saveTrigger(
                schedules.requireTrigger(id).getDefinitionId(), id, body.values(), StpUtil.getLoginIdAsLong()));
    }

    @PostMapping("/triggers/preview")
    @RequiresPermission("admin:job:trigger:view")
    public Result<List<Map<String, Object>>> preview(@Valid @RequestBody TriggerInput body) {
        return Result.success(schedules.preview(body.values(), body.count() == null ? 10 : body.count()));
    }

    @PostMapping("/triggers/preview-details")
    @RequiresPermission("admin:job:trigger:view")
    public Result<JobScheduleService.TriggerPreview> previewDetails(
            @Valid @RequestBody TriggerInput body, @RequestParam(required = false) String asOf) {
        java.time.Instant instant = null;
        if (asOf != null) {
            try {
                if (!asOf.endsWith("Z")) throw new IllegalArgumentException("UTC required");
                instant = java.time.Instant.parse(asOf);
            } catch (java.time.DateTimeException | IllegalArgumentException invalid) {
                throw new IllegalArgumentException("asOf must be a UTC ISO instant", invalid);
            }
        }
        return Result.success(
                schedules.previewDetailed(body.values(), body.count() == null ? 10 : body.count(), instant));
    }

    public record Transition(
            @NotNull @Min(1) Integer expectedVersion,
            @Size(max = 1000) String reason,
            String requestId) {}

    @DeleteMapping("/triggers/{id}")
    @RequiresPermission("admin:job:trigger:edit")
    public Result<Map<String, Object>> archive(@PathVariable long id, @Valid @RequestBody Transition body) {
        return Result.success(
                schedules.transitionTrigger(id, body.expectedVersion(), "ARCHIVE", StpUtil.getLoginIdAsLong()));
    }

    @PostMapping("/triggers/{id}/{action:pause|resume|reset-anchor}")
    @RequiresPermission("admin:job:trigger:edit")
    public Result<Map<String, Object>> action(
            @PathVariable long id, @PathVariable String action, @Valid @RequestBody Transition body) {
        return Result.success(schedules.transitionTrigger(
                id,
                body.expectedVersion(),
                action.replace('-', '_').toUpperCase(java.util.Locale.ROOT),
                StpUtil.getLoginIdAsLong()));
    }

    public record TriggerReplay(
            @NotBlank @Size(max = 128) String requestId,
            @NotNull @Min(1) Integer expectedVersion,
            @NotNull @Min(1) Integer expectedDefinitionVersion,
            @NotBlank @Size(max = 128) String eventId,
            @Size(max = 1000) String reason) {}

    @PostMapping("/triggers/{id}/replay")
    @RequiresPermission("admin:job:execution:execute")
    public Result<Map<String, Object>> replay(@PathVariable long id, @Valid @RequestBody TriggerReplay body) {
        return Result.success(commands.replayTrigger(
                id,
                new JobScheduleCommandService.Replay(
                        body.requestId(),
                        body.expectedVersion(),
                        body.expectedDefinitionVersion(),
                        body.eventId(),
                        body.reason()),
                StpUtil.getLoginIdAsLong()));
    }

    public record CalendarCancel(
            @NotBlank @Size(max = 128) String requestId,
            @NotNull @Min(1) Integer calendarVersion,
            @NotBlank @Size(min = 64, max = 64) String contentHash,
            @Size(max = 1000) String reason) {}

    @PostMapping("/calendars/{id}/executions/cancel-preview")
    @RequiresPermission("admin:job:execution:cancel")
    public Result<Map<String, Object>> previewCalendarCancel(@PathVariable long id) {
        return Result.success(commands.previewCalendarCancel(id));
    }

    @PostMapping("/calendars/{id}/executions/cancel")
    @RequiresPermission("admin:job:execution:cancel")
    public Result<Map<String, Object>> cancelCalendarExecutions(
            @PathVariable long id, @Valid @RequestBody CalendarCancel body) {
        return Result.success(commands.cancelCalendarExecutions(
                id,
                new JobScheduleCommandService.CalendarCancel(
                        body.requestId(), body.calendarVersion(), body.contentHash(), body.reason()),
                StpUtil.getLoginIdAsLong()));
    }

    public record CalendarInput(
            Integer expectedVersion,
            @NotBlank @Size(max = 128) String name,
            @NotBlank @Size(max = 64) String timezone,
            Boolean enabled,
            @Size(max = 1000) String description,
            @Size(max = 7) List<@Min(1) @Max(7) Integer> weekdayRule) {
        Map<String, Object> values() {
            Map<String, Object> result = new LinkedHashMap<>();
            if (expectedVersion != null) result.put("expectedVersion", expectedVersion);
            result.put("name", name);
            result.put("timezone", timezone);
            result.put("enabled", enabled);
            result.put("description", description);
            result.put("weekdayRule", weekdayRule);
            return result;
        }
    }

    @GetMapping("/calendars")
    @RequiresPermission("admin:job:calendar:view")
    public Result<JobScheduleService.CalendarPage> calendars(
            @RequestParam(defaultValue = "1") int pageNum, @RequestParam(defaultValue = "20") int pageSize) {
        return Result.success(schedules.listCalendars(pageNum, pageSize));
    }

    @GetMapping("/calendars/{id}")
    @RequiresPermission("admin:job:calendar:view")
    public Result<Map<String, Object>> calendar(@PathVariable long id) {
        return Result.success(schedules.calendar(id));
    }

    @PostMapping("/calendars")
    @RequiresPermission("admin:job:calendar:edit")
    public Result<Map<String, Object>> createCalendar(@Valid @RequestBody CalendarInput body) {
        return Result.success(schedules.saveCalendar(null, body.values(), StpUtil.getLoginIdAsLong()));
    }

    @PutMapping("/calendars/{id}")
    @RequiresPermission("admin:job:calendar:edit")
    public Result<Map<String, Object>> saveCalendar(@PathVariable long id, @Valid @RequestBody CalendarInput body) {
        return Result.success(schedules.saveCalendar(id, body.values(), StpUtil.getLoginIdAsLong()));
    }

    public record DatePreview(
            @NotEmpty @Size(max = 3660) List<@NotBlank String> dates,
            @NotBlank String action) {}

    public record DateImport(
            @NotNull @Min(1) Integer expectedVersion,
            @NotEmpty @Size(max = 3660) List<@NotBlank String> dates,
            @NotBlank String action,
            @NotBlank @Size(max = 64) String contentHash,
            @Size(max = 1000) String reason) {}

    @PostMapping("/calendars/{id}/dates/preview")
    @RequiresPermission("admin:job:calendar:edit")
    public Result<Map<String, Object>> previewDates(@PathVariable long id, @Valid @RequestBody DatePreview body) {
        return Result.success(schedules.previewDates(id, body.dates(), body.action()));
    }

    @PostMapping("/calendars/{id}/dates/import")
    @RequiresPermission("admin:job:calendar:edit")
    public Result<Map<String, Object>> importDates(@PathVariable long id, @Valid @RequestBody DateImport body) {
        return Result.success(schedules.importDates(
                id,
                body.expectedVersion(),
                body.dates(),
                body.action(),
                body.contentHash(),
                StpUtil.getLoginIdAsLong()));
    }
}
