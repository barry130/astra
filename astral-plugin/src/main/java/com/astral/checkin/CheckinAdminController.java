package com.astral.checkin;

import com.astral.checkin.CheckinDtos.AccountView;
import com.astral.checkin.CheckinDtos.ProviderView;
import com.astral.checkin.CheckinDtos.SiteView;
import com.astral.checkin.CheckinReadService.DailyResultView;
import com.astral.checkin.CheckinReadService.PageView;
import com.astral.checkin.CheckinReadService.ProxyGroupView;
import com.astral.checkin.CheckinReadService.ProxyHealth;
import com.astral.checkin.CheckinReadService.ProxyNodeView;
import com.astral.checkin.CheckinReadService.WorkflowState;
import com.astral.checkin.CheckinReadService.WorkflowView;
import com.astral.common.annotation.RequiresPermission;
import com.astral.common.result.Result;
import java.time.LocalDate;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.format.annotation.DateTimeFormat.ISO;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/admin/plugin/checkin")
public class CheckinAdminController {

    private static final String SITE_VIEW = "admin:checkin:site:view";
    private static final String ACCOUNT_VIEW = "admin:checkin:account:view";
    private static final String PROVIDER_VIEW = "admin:checkin:provider:view";
    private static final String WORKFLOW_VIEW = "admin:checkin:workflow:view";
    private static final String PROXY_VIEW = "admin:checkin:proxy:view";
    private static final String RUN_VIEW = "admin:checkin:run:view";

    private final CheckinReadService reads;
    private final CheckinProviderService providerDetails;

    public CheckinAdminController(CheckinReadService reads, CheckinProviderService providerDetails) {
        this.reads = reads;
        this.providerDetails = providerDetails;
    }

    @GetMapping("/sites")
    @RequiresPermission(SITE_VIEW)
    public Result<PageView<SiteView>> sites(
            @RequestParam(name = "pageNum", defaultValue = "1") int pageNum,
            @RequestParam(name = "pageSize", defaultValue = "20") int pageSize,
            @RequestParam(name = "enabled", required = false) Boolean enabled) {
        return Result.success(reads.sites(pageNum, pageSize, enabled));
    }

    @GetMapping("/sites/{id}")
    @RequiresPermission(SITE_VIEW)
    public Result<SiteView> site(@PathVariable("id") long id) {
        return Result.success(reads.site(id));
    }

    @GetMapping("/accounts")
    @RequiresPermission(ACCOUNT_VIEW)
    public Result<PageView<AccountView>> accounts(
            @RequestParam(name = "pageNum", defaultValue = "1") int pageNum,
            @RequestParam(name = "pageSize", defaultValue = "20") int pageSize,
            @RequestParam(name = "siteId", required = false) Long siteId,
            @RequestParam(name = "enabled", required = false) Boolean enabled) {
        return Result.success(reads.accounts(pageNum, pageSize, siteId, enabled));
    }

    @GetMapping("/accounts/{id}")
    @RequiresPermission(ACCOUNT_VIEW)
    public Result<AccountView> account(@PathVariable("id") long id) {
        return Result.success(reads.account(id));
    }

    @GetMapping("/providers")
    @RequiresPermission(PROVIDER_VIEW)
    public Result<PageView<ProviderView>> providers(
            @RequestParam(name = "pageNum", defaultValue = "1") int pageNum,
            @RequestParam(name = "pageSize", defaultValue = "20") int pageSize,
            @RequestParam(name = "enabled", required = false) Boolean enabled) {
        return Result.success(reads.providers(pageNum, pageSize, enabled));
    }

    @GetMapping("/providers/{id}")
    @RequiresPermission(PROVIDER_VIEW)
    public Result<CheckinProviderService.ProviderDetailView> provider(@PathVariable("id") long id) {
        return Result.success(providerDetails.detail(id));
    }

    @GetMapping("/sites/{id}/workflow-versions")
    @RequiresPermission(value = WORKFLOW_VIEW, name = "签到工作流查看")
    public Result<PageView<WorkflowView>> workflows(
            @PathVariable("id") long id,
            @RequestParam(name = "pageNum", defaultValue = "1") int pageNum,
            @RequestParam(name = "pageSize", defaultValue = "20") int pageSize,
            @RequestParam(name = "state", required = false) WorkflowState state) {
        return Result.success(reads.workflows(pageNum, pageSize, id, state));
    }

    @GetMapping("/workflow-versions/{id}")
    @RequiresPermission(WORKFLOW_VIEW)
    public Result<WorkflowView> workflow(@PathVariable("id") long id) {
        return Result.success(reads.workflow(id));
    }

    @GetMapping("/proxy-groups")
    @RequiresPermission(value = PROXY_VIEW, name = "签到代理查看")
    public Result<PageView<ProxyGroupView>> groups(
            @RequestParam(name = "pageNum", defaultValue = "1") int pageNum,
            @RequestParam(name = "pageSize", defaultValue = "20") int pageSize,
            @RequestParam(name = "enabled", required = false) Boolean enabled) {
        return Result.success(reads.groups(pageNum, pageSize, enabled));
    }

    @GetMapping("/proxy-groups/{id}")
    @RequiresPermission(PROXY_VIEW)
    public Result<ProxyGroupView> group(@PathVariable("id") long id) {
        return Result.success(reads.group(id));
    }

    @GetMapping("/proxy-nodes")
    @RequiresPermission(PROXY_VIEW)
    public Result<PageView<ProxyNodeView>> nodes(
            @RequestParam(name = "pageNum", defaultValue = "1") int pageNum,
            @RequestParam(name = "pageSize", defaultValue = "20") int pageSize,
            @RequestParam(name = "groupId", required = false) Long groupId,
            @RequestParam(name = "enabled", required = false) Boolean enabled,
            @RequestParam(name = "healthState", required = false) ProxyHealth healthState) {
        return Result.success(reads.nodes(pageNum, pageSize, groupId, enabled, healthState));
    }

    @GetMapping("/proxy-nodes/{id}")
    @RequiresPermission(PROXY_VIEW)
    public Result<ProxyNodeView> node(@PathVariable("id") long id) {
        return Result.success(reads.node(id));
    }

    @GetMapping("/daily-results")
    @RequiresPermission(value = RUN_VIEW, name = "签到运行与成果查看")
    public Result<PageView<DailyResultView>> dailyResults(
            @RequestParam(name = "pageNum", defaultValue = "1") int pageNum,
            @RequestParam(name = "pageSize", defaultValue = "20") int pageSize,
            @RequestParam(name = "siteId", required = false) Long siteId,
            @RequestParam(name = "accountId", required = false) Long accountId,
            @RequestParam(name = "fromDate", required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate fromDate,
            @RequestParam(name = "toDate", required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate toDate) {
        return Result.success(reads.dailyResults(pageNum, pageSize, siteId, accountId, fromDate, toDate));
    }

    @GetMapping("/daily-results/{id}")
    @RequiresPermission(RUN_VIEW)
    public Result<DailyResultView> dailyResult(@PathVariable("id") long id) {
        return Result.success(reads.dailyResult(id));
    }
}
