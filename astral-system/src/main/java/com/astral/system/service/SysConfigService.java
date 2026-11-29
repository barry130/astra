package com.astral.system.service;

import com.astral.dao.entity.SysConfig;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import java.io.Serializable;
import java.util.List;

/** General system settings. Job settings have a separate versioned validation boundary. */
public interface SysConfigService {
    Page<SysConfig> page(Page<SysConfig> page);

    SysConfig getById(Serializable id);

    List<SysConfig> list(Wrapper<SysConfig> query);

    void create(SysConfig config);

    boolean patch(Long id, SysConfig patch);

    boolean removeById(Serializable id);

    boolean updateValueByKey(String configKey, String configValue);

    String getConfigValue(String configKey);

    void evictCache();
}
