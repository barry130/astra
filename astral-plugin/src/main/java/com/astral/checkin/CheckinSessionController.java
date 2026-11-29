package com.astral.checkin;

import cn.dev33.satoken.stp.StpUtil;
import com.astral.checkin.CheckinDtos.AccountView;
import com.astral.checkin.CheckinDtos.AuthAttemptView;
import com.astral.checkin.CheckinDtos.CookieImport;
import com.astral.checkin.CheckinService.RevokeSession;
import com.astral.common.annotation.RequiresPermission;
import com.astral.common.result.Result;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/admin/plugin/checkin")
public class CheckinSessionController {
    private final CheckinService checkins;

    public CheckinSessionController(CheckinService checkins) {
        this.checkins = checkins;
    }

    @PostMapping("/accounts/{id}/cookie-imports")
    @RequiresPermission("admin:checkin:credential:edit")
    public Result<AuthAttemptView> importCookies(@PathVariable("id") long id, @RequestBody CookieImport input) {
        return Result.success(checkins.importCandidate(id, StpUtil.getLoginIdAsLong(), input));
    }

    @PostMapping("/accounts/{id}/session/revoke")
    @RequiresPermission("admin:checkin:credential:edit")
    public Result<AccountView> revoke(@PathVariable("id") long id, @RequestBody RevokeSession input) {
        return Result.success(checkins.revokeSession(StpUtil.getLoginIdAsLong(), id, input));
    }
}
