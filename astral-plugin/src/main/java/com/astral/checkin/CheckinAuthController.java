package com.astral.checkin;

import cn.dev33.satoken.stp.StpUtil;
import com.astral.checkin.CheckinDeviceFlowService.AttemptView;
import com.astral.common.annotation.RequiresPermission;
import com.astral.common.result.Result;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Requester-scoped authorization endpoints; verification codes never enter the general account views. */
@RestController
@RequestMapping("/api/v1/admin/plugin/checkin")
@RequiresPermission("admin:checkin:credential:edit")
public class CheckinAuthController {
    private final CheckinDeviceFlowService authorizations;

    public CheckinAuthController(CheckinDeviceFlowService authorizations) {
        this.authorizations = authorizations;
    }

    public record AuthorizationCommand(
            @NotBlank @Size(max = 128) String requestId,
            @NotNull @Min(1) Integer expectedVersion) {}

    public record CancelCommand(@NotBlank @Size(max = 128) String requestId) {}

    @PostMapping("/accounts/{id}/authorizations")
    public Result<AttemptView> start(@PathVariable("id") long id, @Valid @RequestBody AuthorizationCommand command) {
        return Result.success(authorizations.startDeviceFlow(
                id, StpUtil.getLoginIdAsLong(), command.requestId(), command.expectedVersion()));
    }

    @GetMapping("/accounts/{id}/authorizations/active")
    public Result<AttemptView> active(@PathVariable("id") long id) {
        return Result.success(authorizations.activeAuthorization(id, StpUtil.getLoginIdAsLong()));
    }

    @GetMapping("/auth-attempts/{id}")
    public Result<AttemptView> attempt(@PathVariable("id") long id) {
        return Result.success(authorizations.authAttempt(id, StpUtil.getLoginIdAsLong()));
    }

    @PostMapping("/auth-attempts/{id}/cancel")
    public Result<AttemptView> cancel(@PathVariable("id") long id, @Valid @RequestBody CancelCommand command) {
        return Result.success(authorizations.cancelDeviceFlow(id, StpUtil.getLoginIdAsLong(), command.requestId()));
    }

    @PostMapping("/accounts/{id}/session/refresh")
    public Result<AttemptView> refresh(@PathVariable("id") long id, @Valid @RequestBody AuthorizationCommand command) {
        return Result.success(authorizations.refreshProviderGrant(
                id, StpUtil.getLoginIdAsLong(), command.requestId(), command.expectedVersion()));
    }
}
