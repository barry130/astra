package com.astral.system.service.impl;

import com.astral.common.exception.BusinessException;
import com.astral.dao.entity.SysConfig;
import com.astral.dao.mapper.SysConfigMapper;
import com.astral.system.service.SysConfigService;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.Resource;
import java.io.Serializable;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
public class SysConfigServiceImpl implements SysConfigService {
    @Resource
    private SysConfigMapper baseMapper;

    private Cache<String, String> valueCache;

    @PostConstruct
    public void init() {
        valueCache = Caffeine.newBuilder()
                .maximumSize(100)
                .expireAfterWrite(10, TimeUnit.MINUTES)
                .build();
    }

    @Override
    public Page<SysConfig> page(Page<SysConfig> page) {
        return baseMapper.selectPage(page, null);
    }

    @Override
    public SysConfig getById(Serializable id) {
        return baseMapper.selectById(id);
    }

    @Override
    public List<SysConfig> list(Wrapper<SysConfig> query) {
        return baseMapper.selectList(query);
    }

    @Override
    @Transactional
    public void create(SysConfig supplied) {
        Objects.requireNonNull(supplied, "config");
        rejectManagedKey(supplied.getConfigKey());
        validate(supplied, true);
        var config = new SysConfig();
        config.setConfigName(supplied.getConfigName());
        config.setConfigKey(supplied.getConfigKey().trim());
        config.setConfigValue(supplied.getConfigValue());
        config.setConfigType(supplied.getConfigType());
        config.setDescription(supplied.getDescription());
        if (baseMapper.insert(config) != 1) throw new IllegalStateException("Configuration insert failed");
        evictCache();
    }

    @Override
    @Transactional
    public boolean patch(Long id, SysConfig patch) {
        Objects.requireNonNull(patch, "patch");
        rejectManagedKey(patch.getConfigKey());
        validate(patch, false);
        SysConfig current = locked(id);
        if (current == null) return false;
        rejectManagedKey(current.getConfigKey());
        var update = new LambdaUpdateWrapper<SysConfig>().eq(SysConfig::getId, id);
        boolean changed = false;
        if (patch.getConfigName() != null) {
            update.set(SysConfig::getConfigName, patch.getConfigName());
            changed = true;
        }
        if (patch.getConfigKey() != null) {
            update.set(SysConfig::getConfigKey, patch.getConfigKey().trim());
            changed = true;
        }
        if (patch.getConfigValue() != null) {
            update.set(SysConfig::getConfigValue, patch.getConfigValue());
            changed = true;
        }
        if (patch.getConfigType() != null) {
            update.set(SysConfig::getConfigType, patch.getConfigType());
            changed = true;
        }
        if (patch.getDescription() != null) {
            update.set(SysConfig::getDescription, patch.getDescription());
            changed = true;
        }
        if (!changed) return true;
        update.set(SysConfig::getUpdateTime, LocalDateTime.now());
        boolean saved = baseMapper.update(null, update) == 1;
        if (saved) evictCache();
        return saved;
    }

    @Override
    @Transactional
    public boolean removeById(Serializable id) {
        SysConfig current = locked(id);
        if (current == null) return false;
        rejectManagedKey(current.getConfigKey());
        boolean removed = baseMapper.deleteById(id) == 1;
        if (removed) evictCache();
        return removed;
    }

    @Override
    @Transactional
    public boolean updateValueByKey(String configKey, String configValue) {
        rejectManagedKey(configKey);
        if (configKey == null || configKey.isBlank() || configKey.length() > 128) {
            throw BusinessException.of(320, "configKey is required and must contain at most 128 characters");
        }
        SysConfig current = baseMapper.selectOne(new LambdaQueryWrapper<SysConfig>()
                .eq(SysConfig::getConfigKey, configKey.trim())
                .last("FOR UPDATE"));
        if (current == null) return false;
        rejectManagedKey(current.getConfigKey());
        boolean saved = baseMapper.update(
                        null,
                        new LambdaUpdateWrapper<SysConfig>()
                                .eq(SysConfig::getId, current.getId())
                                .eq(SysConfig::getConfigKey, configKey.trim())
                                .set(SysConfig::getConfigValue, configValue)
                                .set(SysConfig::getUpdateTime, LocalDateTime.now()))
                == 1;
        if (saved) evictCache();
        return saved;
    }

    private SysConfig locked(Serializable id) {
        return baseMapper.selectOne(
                new LambdaQueryWrapper<SysConfig>().eq(SysConfig::getId, id).last("FOR UPDATE"));
    }

    private static void rejectManagedKey(String key) {
        if (key != null && key.trim().toLowerCase(Locale.ROOT).startsWith("job.")) {
            throw new BusinessException("JOB_SETTINGS_MANAGED");
        }
    }

    private static void validate(SysConfig config, boolean creating) {
        if (creating && (config.getConfigName() == null || config.getConfigKey() == null)) {
            throw BusinessException.of(320, "configName and configKey are required");
        }
        if (config.getConfigName() != null && config.getConfigName().length() > 128
                || config.getConfigKey() != null
                        && (config.getConfigKey().isBlank()
                                || config.getConfigKey().length() > 128)
                || config.getDescription() != null && config.getDescription().length() > 256) {
            throw BusinessException.of(320, "Configuration field exceeds its allowed length");
        }
    }

    @Override
    public String getConfigValue(String configKey) {
        return valueCache.get(configKey, key -> {
            SysConfig config =
                    baseMapper.selectOne(new LambdaQueryWrapper<SysConfig>().eq(SysConfig::getConfigKey, key));
            return config != null ? config.getConfigValue() : null;
        });
    }

    @Override
    public void evictCache() {
        if (TransactionSynchronizationManager.isSynchronizationActive()
                && TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    valueCache.invalidateAll();
                }
            });
        } else {
            valueCache.invalidateAll();
        }
    }
}
