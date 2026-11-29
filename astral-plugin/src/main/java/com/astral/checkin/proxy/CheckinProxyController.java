package com.astral.checkin.proxy;

import cn.dev33.satoken.stp.StpUtil;
import com.astral.checkin.proxy.CheckinProxyService.GroupInput;
import com.astral.checkin.proxy.CheckinProxyService.GroupProbeResult;
import com.astral.checkin.proxy.CheckinProxyService.GroupView;
import com.astral.checkin.proxy.CheckinProxyService.NodeInput;
import com.astral.checkin.proxy.CheckinProxyService.NodeView;
import com.astral.checkin.proxy.CheckinProxyService.UnhealthyNodeDeleteResult;
import com.astral.common.annotation.RequiresPermission;
import com.astral.common.result.Result;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/admin/plugin/checkin")
public class CheckinProxyController {
    private static final String VIEW = "admin:checkin:proxy:view";
    private static final String EDIT = "admin:checkin:proxy:edit";

    private final CheckinProxyService proxies;

    public CheckinProxyController(CheckinProxyService proxies) {
        this.proxies = proxies;
    }

    @GetMapping("/proxy-capabilities")
    @RequiresPermission(VIEW)
    public Result<Capabilities> capabilities() {
        return Result.success(new Capabilities(XrayTunnel.available(), XrayTunnel.hysteria2Available()));
    }

    @GetMapping("/proxy-groups/{id}/settings")
    @RequiresPermission(VIEW)
    public Result<GroupView> groupSettings(@PathVariable("id") long id) {
        return Result.success(proxies.groupSettings(id));
    }

    @PostMapping("/proxy-groups")
    @RequiresPermission(EDIT)
    public Result<GroupView> createGroup(@RequestBody GroupInput input) {
        return Result.success(proxies.createGroup(actor(), input));
    }

    @PutMapping("/proxy-groups/{id}")
    @RequiresPermission(EDIT)
    public Result<GroupView> updateGroup(@PathVariable("id") long id, @RequestBody GroupInput input) {
        return Result.success(proxies.updateGroup(actor(), id, input));
    }

    @PostMapping("/proxy-groups/{id}/archive")
    @RequiresPermission(EDIT)
    public Result<Void> archiveGroup(@PathVariable("id") long id, @Valid @RequestBody Archive input) {
        proxies.archiveGroup(actor(), id, input.expectedVersion());
        return Result.success(null);
    }

    @PostMapping("/proxy-groups/{id}/probe")
    @RequiresPermission(EDIT)
    public Result<GroupProbeResult> probeGroup(@PathVariable("id") long id) {
        return Result.success(proxies.requestGroupProbe(actor(), id));
    }

    @PostMapping("/proxy-groups/{id}/delete-unhealthy")
    @RequiresPermission(EDIT)
    public Result<UnhealthyNodeDeleteResult> deleteUnhealthyNodes(@PathVariable("id") long id) {
        return Result.success(proxies.deleteUnhealthyNodes(actor(), id));
    }

    @PostMapping("/proxy-groups/{id}/restore")
    @RequiresPermission(EDIT)
    public Result<GroupView> restoreGroup(@PathVariable("id") long id, @RequestBody GroupInput input) {
        return Result.success(proxies.restoreGroup(actor(), id, input));
    }

    @PostMapping("/proxy-groups/{id}/delete")
    @RequiresPermission(EDIT)
    public Result<Void> deleteGroup(@PathVariable("id") long id, @Valid @RequestBody Archive input) {
        proxies.deleteGroup(actor(), id, input.expectedVersion());
        return Result.success(null);
    }

    @GetMapping("/proxy-nodes/{id}/settings")
    @RequiresPermission(VIEW)
    public Result<NodeView> nodeSettings(@PathVariable("id") long id) {
        return Result.success(proxies.nodeSettings(id));
    }

    @PostMapping("/proxy-nodes")
    @RequiresPermission(EDIT)
    public Result<NodeView> createNode(@RequestBody NodeInput input) {
        return Result.success(proxies.createNode(actor(), input));
    }

    @PutMapping("/proxy-nodes/{id}")
    @RequiresPermission(EDIT)
    public Result<NodeView> updateNode(@PathVariable("id") long id, @RequestBody NodeInput input) {
        return Result.success(proxies.updateNode(actor(), id, input));
    }

    @PostMapping("/proxy-nodes/{id}/probe")
    @RequiresPermission(EDIT)
    public Result<Void> probe(@PathVariable("id") long id) {
        proxies.requestProbe(actor(), id);
        return Result.success(null);
    }

    @PostMapping("/proxy-nodes/{id}/archive")
    @RequiresPermission(EDIT)
    public Result<Void> archiveNode(@PathVariable("id") long id, @Valid @RequestBody Archive input) {
        proxies.archiveNode(actor(), id, input.expectedVersion());
        return Result.success(null);
    }

    @PostMapping("/proxy-nodes/{id}/restore")
    @RequiresPermission(EDIT)
    public Result<NodeView> restoreNode(@PathVariable("id") long id, @RequestBody NodeInput input) {
        return Result.success(proxies.restoreNode(actor(), id, input));
    }

    @PostMapping("/proxy-nodes/{id}/delete")
    @RequiresPermission(EDIT)
    public Result<Void> deleteNode(@PathVariable("id") long id, @Valid @RequestBody Archive input) {
        proxies.deleteNode(actor(), id, input.expectedVersion());
        return Result.success(null);
    }

    private static long actor() {
        return StpUtil.getLoginIdAsLong();
    }

    public record Archive(@NotNull @Positive Integer expectedVersion) {}

    public record Capabilities(boolean vlessAvailable, boolean hysteria2Available) {}
}
