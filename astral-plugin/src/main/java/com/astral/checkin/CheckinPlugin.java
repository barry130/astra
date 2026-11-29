package com.astral.checkin;

import com.astral.plugin.api.AstralPlugin;
import com.astral.plugin.api.PermissionProvider;
import com.astral.plugin.api.PluginFrontendExtension;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;

/** Registers the backend slice. Navigation is added with the corresponding management page. */
@Configuration(proxyBeanMethods = false)
@MapperScan(basePackageClasses = CheckinPlugin.class, annotationClass = Mapper.class)
public class CheckinPlugin implements AstralPlugin, PermissionProvider, PluginFrontendExtension {

    public static final String ID = "checkin";
    private final boolean enabledByDefault;

    public CheckinPlugin(@Value("${astral.plugins.checkin.enabled:false}") boolean enabledByDefault) {
        this.enabledByDefault = enabledByDefault;
    }

    @Override
    public String getPluginId() {
        return ID;
    }

    @Override
    public String getPluginName() {
        return "网站任务";
    }

    @Override
    public String getVersion() {
        return "0.1.0";
    }

    @Override
    public String getDescription() {
        return "为定时任务提供网站操作与账号授权；在定时任务页面统一配置";
    }

    @Override
    public boolean isEnabled() {
        return enabledByDefault;
    }

    @Override
    public List<String> getApiPrefixes() {
        return List.of("/api/v1/admin/plugin/checkin");
    }

    @Override
    public List<NavItem> getNavItems() {
        return List.of(new NavItem("定时任务", "/dashboard/job", "CalendarClock", "admin:checkin:site:view", 80));
    }

    @Override
    public List<PermissionDef> getPermissions() {
        return List.of(
                permission("site:view", "签到站点查看"),
                permission("site:edit", "签到站点编辑"),
                permission("account:view", "签到账号查看"),
                permission("account:edit", "签到账号编辑"),
                permission("workflow:view", "签到工作流查看"),
                permission("workflow:edit", "签到工作流编辑"),
                permission("provider:view", "签到授权提供方查看"),
                permission("credential:edit", "签到凭据编辑"),
                permission("run:view", "签到运行查看"),
                permission("run:execute", "签到运行执行"),
                permission("run:reconcile", "签到运行核验"),
                permission("artifact:view", "签到附件查看"),
                permission("proxy:view", "签到代理查看"),
                permission("proxy:edit", "签到代理编辑"));
    }

    private static PermissionDef permission(String suffix, String title) {
        return new PermissionDef("admin:checkin:" + suffix, title, ID, TYPE_API, title);
    }
}
