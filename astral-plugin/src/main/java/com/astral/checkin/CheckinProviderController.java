package com.astral.checkin;

import cn.dev33.satoken.stp.StpUtil;
import com.astral.checkin.CheckinProviderService.ClearProviderSecret;
import com.astral.checkin.CheckinProviderService.CreateProvider;
import com.astral.checkin.CheckinProviderService.ProviderDetailView;
import com.astral.checkin.CheckinProviderService.UpdateProvider;
import com.astral.common.annotation.RequiresPermission;
import com.astral.common.result.Result;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Admin write endpoints for check-in providers. The detail read stays on the existing GET /providers/{id},
 * which delegates to the same service view.
 */
@RestController
@RequestMapping("/api/v1/admin/plugin/checkin")
public class CheckinProviderController {

    private static final String PROVIDER_EDIT = "admin:checkin:provider:edit";

    private final CheckinProviderService providers;

    public CheckinProviderController(CheckinProviderService providers) {
        this.providers = providers;
    }

    @PostMapping("/providers")
    @RequiresPermission(PROVIDER_EDIT)
    public Result<ProviderDetailView> createProvider(@RequestBody CreateProvider input) {
        return Result.success(providers.create(actor(), input));
    }

    @PutMapping("/providers/{id}")
    @RequiresPermission(PROVIDER_EDIT)
    public Result<ProviderDetailView> updateProvider(@PathVariable("id") long id, @RequestBody UpdateProvider input) {
        return Result.success(providers.update(actor(), id, input));
    }

    @PostMapping("/providers/{id}/clear-client-secret")
    @RequiresPermission(PROVIDER_EDIT)
    public Result<ProviderDetailView> clearClientSecret(
            @PathVariable("id") long id, @RequestBody ClearProviderSecret input) {
        return Result.success(providers.clearClientSecret(actor(), id, input.expectedVersion()));
    }

    private static long actor() {
        return StpUtil.getLoginIdAsLong();
    }
}
