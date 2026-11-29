package com.astral.checkin;

import cn.dev33.satoken.stp.StpUtil;
import com.astral.checkin.CheckinJobTemplateService.ApplyPreview;
import com.astral.checkin.CheckinJobTemplateService.ApplyResult;
import com.astral.checkin.CheckinJobTemplateService.JobTemplateView;
import com.astral.common.annotation.RequiresPermission;
import com.astral.common.annotation.RequiresPermission.Mode;
import com.astral.common.result.Result;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/admin/plugin/checkin")
public class CheckinJobTemplateController {
    private static final String SITE_VIEW = "admin:checkin:site:view";
    private static final String SITE_EDIT = "admin:checkin:site:edit";
    private static final String ACCOUNT_EDIT = "admin:checkin:account:edit";

    private final CheckinJobTemplateService templates;

    public CheckinJobTemplateController(CheckinJobTemplateService templates) {
        this.templates = templates;
    }

    @GetMapping("/sites/{siteId}/daily-summary")
    @RequiresPermission(SITE_VIEW)
    public Result<CheckinJobTemplateService.DailySummaryConfig> dailySummary(@PathVariable long siteId) {
        return Result.success(templates.dailySummary(siteId));
    }

    @PutMapping("/sites/{siteId}/daily-summary")
    @RequiresPermission(SITE_EDIT)
    public Result<CheckinJobTemplateService.DailySummaryConfig> saveDailySummary(
            @PathVariable long siteId, @RequestBody Map<String, Object> input) {
        return Result.success(templates.saveDailySummary(actor(), siteId, input));
    }

    @GetMapping("/sites/{siteId}/job-template")
    @RequiresPermission(SITE_VIEW)
    public Result<JobTemplateView> view(@PathVariable long siteId) {
        return Result.success(templates.view(siteId));
    }

    @PutMapping("/sites/{siteId}/job-template")
    @RequiresPermission(SITE_EDIT)
    public Result<JobTemplateView> save(@PathVariable long siteId, @RequestBody Map<String, Object> input) {
        return Result.success(templates.save(actor(), siteId, input));
    }

    @PostMapping("/sites/{siteId}/apply-job-template/preview")
    @RequiresPermission(SITE_VIEW)
    public Result<ApplyPreview> preview(@PathVariable long siteId, @RequestBody Map<String, Object> input) {
        return Result.success(templates.preview(actor(), siteId, input));
    }

    @PostMapping("/sites/{siteId}/apply-job-template")
    @RequiresPermission(
            value = {SITE_EDIT, ACCOUNT_EDIT},
            mode = Mode.ALL)
    public Result<ApplyResult> apply(@PathVariable long siteId, @RequestBody Map<String, Object> input) {
        return Result.success(templates.apply(actor(), siteId, input));
    }

    private static long actor() {
        return StpUtil.getLoginIdAsLong();
    }
}
