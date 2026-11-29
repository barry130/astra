package com.astral.checkin.proxy;

import cn.dev33.satoken.stp.StpUtil;
import com.astral.common.annotation.RequiresPermission;
import com.astral.common.result.Result;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/admin/plugin/checkin/proxy-groups/{id}/subscription")
public class CheckinProxySubscriptionController {
    private final CheckinProxySubscriptionService subscriptions;

    public CheckinProxySubscriptionController(CheckinProxySubscriptionService subscriptions) {
        this.subscriptions = subscriptions;
    }

    @GetMapping
    @RequiresPermission("admin:checkin:proxy:view")
    public Result<CheckinProxySubscriptionService.Settings> settings(@PathVariable("id") long id) {
        return Result.success(subscriptions.settings(id));
    }

    @PostMapping("/preview")
    @RequiresPermission("admin:checkin:proxy:edit")
    public Result<CheckinProxySubscriptionService.Preview> preview(
            @PathVariable("id") long id, @RequestBody CheckinProxySubscriptionService.PreviewInput input) {
        return Result.success(subscriptions.preview(StpUtil.getLoginIdAsLong(), id, input));
    }

    @PostMapping("/import")
    @RequiresPermission("admin:checkin:proxy:edit")
    public Result<CheckinProxySubscriptionService.ImportResult> apply(
            @PathVariable("id") long id, @RequestBody CheckinProxySubscriptionService.ApplyInput input) {
        return Result.success(subscriptions.apply(StpUtil.getLoginIdAsLong(), id, input));
    }

    @PostMapping("/clear")
    @RequiresPermission("admin:checkin:proxy:edit")
    public Result<Void> clear(@PathVariable("id") long id, @Valid @RequestBody CheckinProxyController.Archive input) {
        subscriptions.clear(StpUtil.getLoginIdAsLong(), id, input.expectedVersion());
        return Result.success(null);
    }
}
