package com.astral.checkin;

import cn.dev33.satoken.stp.StpUtil;
import com.astral.checkin.CheckinDtos.AccountView;
import com.astral.checkin.CheckinDtos.ArchiveAccount;
import com.astral.checkin.CheckinDtos.ArchiveSite;
import com.astral.checkin.CheckinDtos.CreateAccount;
import com.astral.checkin.CheckinDtos.CreateSite;
import com.astral.checkin.CheckinDtos.ExpectedSiteVersion;
import com.astral.checkin.CheckinDtos.PatchAccount;
import com.astral.checkin.CheckinDtos.PatchSite;
import com.astral.checkin.CheckinDtos.SaveWorkflow;
import com.astral.checkin.CheckinDtos.SiteView;
import com.astral.checkin.CheckinDtos.UpdateAccount;
import com.astral.checkin.CheckinDtos.UpdateSite;
import com.astral.checkin.CheckinDtos.WorkflowValidation;
import com.astral.checkin.CheckinReadService.WorkflowView;
import com.astral.common.annotation.RequiresPermission;
import com.astral.common.result.Result;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/admin/plugin/checkin")
public class CheckinAdminWriteController {
    private static final String SITE_EDIT = "admin:checkin:site:edit";
    private static final String WORKFLOW_EDIT = "admin:checkin:workflow:edit";
    private final CheckinService checkins;
    private final CheckinWorkflowService workflows;

    public CheckinAdminWriteController(CheckinService checkins, CheckinWorkflowService workflows) {
        this.checkins = checkins;
        this.workflows = workflows;
    }

    @PostMapping("/sites")
    @RequiresPermission(SITE_EDIT)
    public Result<SiteView> createSite(@RequestBody CreateSite input) {
        return Result.success(checkins.createSite(actor(), input));
    }

    @PutMapping("/sites/{id}")
    @RequiresPermission(SITE_EDIT)
    public Result<SiteView> updateSite(@PathVariable("id") long id, @RequestBody UpdateSite input) {
        return Result.success(checkins.updateSite(actor(), id, input));
    }

    @PatchMapping("/sites/{id}")
    @RequiresPermission(SITE_EDIT)
    public Result<SiteView> patchSite(@PathVariable("id") long id, @RequestBody PatchSite input) {
        return Result.success(checkins.patchSite(actor(), id, input));
    }

    @PostMapping("/sites/{id}/archive")
    @RequiresPermission(SITE_EDIT)
    public Result<SiteView> archiveSite(@PathVariable("id") long id, @RequestBody ArchiveSite input) {
        return Result.success(checkins.archiveSite(actor(), id, input));
    }

    @PostMapping("/sites/{id}/workflow-versions")
    @RequiresPermission(WORKFLOW_EDIT)
    public Result<WorkflowView> createWorkflowDraft(@PathVariable("id") long siteId, @RequestBody SaveWorkflow input) {
        return Result.success(workflows.createDraft(actor(), siteId, input));
    }

    @PostMapping("/workflow-versions/{id}/validate")
    @RequiresPermission(WORKFLOW_EDIT)
    public Result<WorkflowValidation> validateWorkflow(@PathVariable("id") long workflowId) {
        return Result.success(workflows.validate(workflowId));
    }

    @PostMapping("/workflow-versions/{id}/publish")
    @RequiresPermission(WORKFLOW_EDIT)
    public Result<WorkflowView> publishWorkflow(
            @PathVariable("id") long workflowId, @RequestBody ExpectedSiteVersion input) {
        if (input == null) throw new IllegalArgumentException("expectedSiteVersion is required");
        return Result.success(workflows.publish(actor(), workflowId, input.expectedSiteVersion()));
    }

    @PostMapping("/accounts")
    @RequiresPermission("admin:checkin:account:edit")
    public Result<AccountView> createAccount(@RequestBody CreateAccount input) {
        return Result.success(checkins.createAccount(actor(), input));
    }

    @PutMapping("/accounts/{id}")
    @RequiresPermission("admin:checkin:account:edit")
    public Result<AccountView> updateAccount(@PathVariable("id") long id, @RequestBody UpdateAccount input) {
        return Result.success(checkins.updateAccount(actor(), id, input));
    }

    @PatchMapping("/accounts/{id}")
    @RequiresPermission("admin:checkin:account:edit")
    public Result<AccountView> patchAccount(@PathVariable("id") long id, @RequestBody PatchAccount input) {
        return Result.success(checkins.patchAccount(actor(), id, input));
    }

    @PostMapping("/accounts/{id}/archive")
    @RequiresPermission("admin:checkin:account:edit")
    public Result<AccountView> archiveAccount(@PathVariable("id") long id, @RequestBody ArchiveAccount input) {
        return Result.success(checkins.archiveAccount(actor(), id, input));
    }

    private static long actor() {
        return StpUtil.getLoginIdAsLong();
    }
}
