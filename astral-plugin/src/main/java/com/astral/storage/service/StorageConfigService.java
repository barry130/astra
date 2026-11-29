package com.astral.storage.service;

import com.astral.common.exception.BusinessException;
import com.astral.storage.dto.StorageDtos;
import com.astral.storage.entity.StorageConfigEntity;
import com.astral.storage.mapper.StorageConfigMapper;
import com.astral.storage.mapper.StorageFileMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import jakarta.annotation.Resource;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 存储配置服务（多 Provider：TELEGRAM Worker 直连 / R2 / S3 兼容 / 腾讯 COS / 阿里 OSS / 七牛 S3 网关 / 又拍云）
 * <p>Bot Token 保存在 Cloudflare Worker Secret，本服务只管理非敏感连接信息；
 * 对象存储系凭证保存在 provider_options（接口返回时打码）。</p>
 */
@Slf4j
@Service
public class StorageConfigService {

    private static final String TABLE = "sys_storage_config";

    @Resource
    private StorageConfigMapper configMapper;

    @Resource
    private StorageFileMapper fileMapper;

    @Resource
    private com.astral.storage.mapper.StorageFolderConfigMapper folderConfigMapper;

    @Resource
    private com.astral.storage.mapper.StoragePermissionConfigMapper permissionConfigMapper;

    @Resource
    private StorageAuditService auditService;

    @Resource
    private S3ObjectService s3ObjectService;

    @Resource
    private CosApiService cosApiService;

    @Resource
    private OssApiService ossApiService;

    @Resource
    private UpyunApiService upyunApiService;

    /** 服务端内部的配置读取缓存（文件操作/默认配置解析），写路径本类负责失效 */
    @Resource
    private StorageConfigCache configCache;

    @Resource
    private WorkerCachePurgeService workerCachePurgeService;

    @Resource
    private ObjectMapper objectMapper;

    @Value("${astral.job.artifacts.storage-config-id:0}")
    private long artifactConfigId;

    public List<StorageConfigEntity> listAll() {
        List<StorageConfigEntity> list = configMapper.selectList(new LambdaQueryWrapper<StorageConfigEntity>()
                .orderByDesc(StorageConfigEntity::getIsDefault)
                .orderByAsc(StorageConfigEntity::getId));
        list.replaceAll(this::safeForOutput);
        return list;
    }

    public Page<StorageConfigEntity> page(long current, long size) {
        Page<StorageConfigEntity> result = configMapper.selectPage(
                new Page<>(current, size),
                new LambdaQueryWrapper<StorageConfigEntity>()
                        .orderByDesc(StorageConfigEntity::getIsDefault)
                        .orderByAsc(StorageConfigEntity::getId));
        result.getRecords().replaceAll(this::safeForOutput);
        return result;
    }

    /**
     * 读取配置（对外安全视图）。
     *
     * <p>CUSTOM_HTTP 只返回安全摘要副本：{@code providerOptions} 里是凭据信封，
     * 旧任务/文件链路仍可能直接复用返回实体，不能让它带出明文（设计 §4.1）。
     * 服务端内部需要完整原始行的调用方请用 {@link #requireConfig(Long)}。</p>
     */
    public StorageConfigEntity getById(Long id) {
        return safeForOutput(requireConfig(id));
    }

    /** 读取配置原始行：仅供服务端内部使用，绝不可直接作为接口响应 */
    private StorageConfigEntity requireConfig(Long id) {
        StorageConfigEntity config = configMapper.selectById(id);
        if (config == null) {
            throw new BusinessException("STORAGE002");
        }
        return config;
    }

    /** 解析默认启用的存储配置（STORAGE004）：高频读（QtMediaService 每次上传），走进程内缓存 */
    public StorageConfigEntity requireDefaultEnabled() {
        StorageConfigEntity config = configCache.getDefaultEnabled();
        if (config == null) {
            throw new BusinessException("STORAGE004");
        }
        return config;
    }

    public StorageConfigEntity create(StorageDtos.ConfigCreateReq req, String operator) {
        if (req.name() == null || req.name().isBlank() || req.name().length() > 128) {
            throw new BusinessException("COMMON002", "配置名称不能为空且不超过 128 字符");
        }
        // CUSTOM_HTTP 走新渠道链（HttpStorageConfigService），旧 CRUD 一律 STORAGE039
        requireLegacyProviderType(req.providerType());
        String providerType = normalizeProvider(req.providerType());
        Long exists = configMapper.selectCount(new LambdaQueryWrapper<StorageConfigEntity>()
                .eq(StorageConfigEntity::getName, req.name().trim()));
        if (exists != null && exists > 0) {
            throw new BusinessException("COMMON002", "配置名称已存在");
        }
        String optionsJson = validateAndNormalizeOptions(providerType, req.providerOptions(), null);
        if (StorageConfigEntity.PROVIDER_TELEGRAM.equals(providerType)) {
            validateTelegram(req.chatId(), req.workerBaseUrl());
        }
        StorageConfigEntity config = new StorageConfigEntity();
        config.setName(req.name().trim());
        config.setProviderType(providerType);
        config.setChatId(req.chatId());
        config.setWorkerBaseUrl(req.workerBaseUrl());
        config.setProviderOptions(optionsJson);
        config.setMaxFileSize(req.maxFileSize());
        config.setRemark(req.remark());
        config.setStatus(StorageConfigEntity.STATUS_ENABLED);
        // 首个配置自动设为默认
        Long total = configMapper.selectCount(null);
        config.setIsDefault(total == null || total == 0 ? 1 : 0);
        config.setHealthStatus(StorageConfigEntity.HEALTH_UNKNOWN);
        config.setCreateBy(operator);
        config.setUpdateBy(operator);
        configMapper.insert(config);
        configCache.evictAll();
        auditService.record(
                "CONFIG_CREATE",
                "USER",
                operator,
                "CONFIG",
                String.valueOf(config.getId()),
                "name=" + config.getName() + " provider=" + providerType,
                "OK");
        return redactSecret(config);
    }

    @Transactional
    public StorageConfigEntity update(Long id, StorageDtos.ConfigUpdateReq req, String operator) {
        requireLegacyProvider(requireConfig(id));
        StorageConfigEntity config = lockConfig(id);
        requireLegacyProvider(config);
        String providerType = normalizeProvider(config.getProviderType());
        String optionsJson = validateAndNormalizeOptions(providerType, req.providerOptions(), config);
        protectArtifactConfiguration(config, optionsJson);
        if (StorageConfigEntity.PROVIDER_TELEGRAM.equals(providerType)) {
            validateTelegram(req.chatId(), req.workerBaseUrl());
        }
        config.setChatId(req.chatId());
        config.setWorkerBaseUrl(req.workerBaseUrl());
        config.setProviderOptions(optionsJson);
        config.setMaxFileSize(req.maxFileSize());
        config.setRemark(req.remark());
        if (req.status() != null && !req.status().isBlank()) {
            if (!StorageConfigEntity.STATUS_ENABLED.equals(req.status())
                    && !StorageConfigEntity.STATUS_DISABLED.equals(req.status())) {
                throw new BusinessException("COMMON002", "非法的状态值");
            }
            config.setStatus(req.status());
        }
        config.setUpdateBy(operator);
        config.setHealthStatus(StorageConfigEntity.HEALTH_UNKNOWN);
        configMapper.update(
                null,
                new LambdaUpdateWrapper<StorageConfigEntity>()
                        .eq(StorageConfigEntity::getId, id)
                        .set(req.chatId() != null, StorageConfigEntity::getChatId, req.chatId())
                        .set(req.workerBaseUrl() != null, StorageConfigEntity::getWorkerBaseUrl, req.workerBaseUrl())
                        .set(optionsJson != null, StorageConfigEntity::getProviderOptions, optionsJson)
                        .set(req.maxFileSize() != null, StorageConfigEntity::getMaxFileSize, req.maxFileSize())
                        .set(req.remark() != null, StorageConfigEntity::getRemark, req.remark())
                        .set(StorageConfigEntity::getStatus, config.getStatus())
                        .set(StorageConfigEntity::getUpdateBy, operator)
                        .set(StorageConfigEntity::getHealthStatus, StorageConfigEntity.HEALTH_UNKNOWN)
                        .set(StorageConfigEntity::getUpdateTime, LocalDateTime.now(java.time.ZoneOffset.UTC)));
        configCache.evictAll();
        // 停用（ENABLED→DISABLED）时失效该配置下全部文件的边缘缓存：
        // 停用不递增 contentVersion，旧 URL 在签名有效期内仍可从缓存出图
        if (StorageConfigEntity.STATUS_DISABLED.equals(config.getStatus())) {
            purgeConfigWorkerCache(config);
        }
        auditService.record("CONFIG_UPDATE", "USER", operator, "CONFIG", String.valueOf(id), null, "OK");
        return redactSecret(requireConfig(id));
    }

    @Transactional
    public void delete(Long id, String operator) {
        requireLegacyProvider(requireConfig(id));
        StorageConfigEntity config = lockConfig(id);
        if (artifactConfigId == id || configMapper.hasRetainedArtifacts(id)) {
            throw new BusinessException("ARTIFACT_OWNER_ACTION_REQUIRED");
        }
        // CUSTOM_HTTP 的引用检查（文件/文件夹绑定/授权绑定）在新渠道链路里，旧路由直接拒绝
        requireLegacyProvider(config);
        Long fileCount = fileMapper.selectCount(new LambdaQueryWrapper<com.astral.storage.entity.StorageFileEntity>()
                .eq(com.astral.storage.entity.StorageFileEntity::getStorageConfigId, id));
        if (fileCount != null && fileCount > 0) {
            throw new BusinessException("COMMON002", "该配置仍被 " + fileCount + " 个文件引用，无法删除");
        }
        Long folderBindingCount = folderConfigMapper.selectCount(
                new LambdaQueryWrapper<com.astral.storage.entity.StorageFolderConfigEntity>()
                        .eq(com.astral.storage.entity.StorageFolderConfigEntity::getStorageConfigId, id));
        if (folderBindingCount != null && folderBindingCount > 0) {
            throw new BusinessException("COMMON002", "该配置仍被 " + folderBindingCount + " 个文件夹绑定引用，无法删除");
        }
        Long grantBindingCount = permissionConfigMapper.selectCount(
                new LambdaQueryWrapper<com.astral.storage.entity.StoragePermissionConfigEntity>()
                        .eq(com.astral.storage.entity.StoragePermissionConfigEntity::getStorageConfigId, id));
        if (grantBindingCount != null && grantBindingCount > 0) {
            throw new BusinessException("COMMON002", "该配置仍被 " + grantBindingCount + " 个授权绑定引用，无法删除");
        }
        configMapper.deleteById(id);
        configCache.evictAll();
        auditService.record(
                "CONFIG_DELETE", "USER", operator, "CONFIG", String.valueOf(id), "name=" + config.getName(), "OK");
    }

    private StorageConfigEntity lockConfig(Long id) {
        fileMapper.lockUploadKey("storage-folder-tree");
        StorageConfigEntity config = configMapper.lockForSend(id);
        if (config == null) throw new BusinessException("STORAGE002");
        return config;
    }

    private void protectArtifactConfiguration(StorageConfigEntity config, String nextOptions) {
        boolean retained = configMapper.hasRetainedArtifacts(config.getId());
        if (!retained && artifactConfigId != config.getId()) return;
        if (!ProviderSupport.isS3Family(config.getProviderType())) {
            throw new BusinessException("ARTIFACT_OWNER_ACTION_REQUIRED");
        }
        StorageConfigEntity candidate = new StorageConfigEntity();
        candidate.setProviderType(config.getProviderType());
        candidate.setProviderOptions(nextOptions);
        var before = s3ObjectService.optionsOf(config);
        var after = s3ObjectService.optionsOf(candidate);
        boolean publicUrl =
                after.publicBaseUrl() != null && !after.publicBaseUrl().isBlank();
        boolean redirected = !java.util.Objects.equals(before.endpoint(), after.endpoint())
                || !java.util.Objects.equals(before.region(), after.region())
                || !java.util.Objects.equals(before.bucket(), after.bucket());
        if (publicUrl || retained && redirected) {
            throw new BusinessException("ARTIFACT_OWNER_ACTION_REQUIRED");
        }
    }

    /**
     * 失效一个 TELEGRAM 配置下全部可用文件的 Worker 边缘缓存（尽力而为，异步逐文件）。
     * <p>停用配置时调用；删除配置时文件数为 0 无需清理。失败只记日志，
     * 残余副本最多存活一个边缘缓存 TTL 窗口。</p>
     */
    private void purgeConfigWorkerCache(StorageConfigEntity config) {
        try {
            List<com.astral.storage.entity.StorageFileEntity> files =
                    fileMapper.selectList(new LambdaQueryWrapper<com.astral.storage.entity.StorageFileEntity>()
                            .eq(com.astral.storage.entity.StorageFileEntity::getStorageConfigId, config.getId())
                            .eq(
                                    com.astral.storage.entity.StorageFileEntity::getStatus,
                                    com.astral.storage.entity.StorageFileEntity.STATUS_AVAILABLE));
            for (com.astral.storage.entity.StorageFileEntity file : files) {
                workerCachePurgeService.purgeFileAsync(
                        config,
                        file.getPublicId(),
                        file.getContentVersion() == null ? 1L : file.getContentVersion(),
                        null);
            }
            log.info("[Storage] 配置停用，已触发 Worker 缓存失效: configId={}, files={}", config.getId(), files.size());
        } catch (Exception e) {
            log.warn("[Storage] 配置停用触发缓存失效异常: configId={}, {}", config.getId(), e.getMessage());
        }
    }

    /** 设为默认配置（全表唯一默认） */
    public void setDefault(Long id, String operator) {
        requireLegacyProvider(requireConfig(id));
        configMapper.update(
                null,
                new LambdaUpdateWrapper<StorageConfigEntity>()
                        .eq(StorageConfigEntity::getIsDefault, 1)
                        .set(StorageConfigEntity::getIsDefault, 0));
        configMapper.update(
                null,
                new LambdaUpdateWrapper<StorageConfigEntity>()
                        .eq(StorageConfigEntity::getId, id)
                        .set(StorageConfigEntity::getIsDefault, 1));
        configCache.evictAll();
        auditService.record("CONFIG_SET_DEFAULT", "USER", operator, "CONFIG", String.valueOf(id), null, "OK");
    }

    /**
     * 连接测试：TELEGRAM 请求 Worker /healthz（内部 getMe）；
     * S3 系/COS/OSS/UPYUN 由各适配服务执行桶级只读请求。
     * 只发出小体积请求，不涉及文件内容。
     */
    public StorageDtos.ConfigTestResp test(Long id, String operator) {
        StorageConfigEntity config = requireConfig(id);
        // CUSTOM_HTTP 的真实测试走 POST /http-configs/{id}/test，旧路由直接拒绝
        requireLegacyProvider(config);
        String providerType = normalizeProvider(config.getProviderType());
        String message;
        String botUsername = null;
        String health;
        if (StorageConfigEntity.PROVIDER_TELEGRAM.equals(providerType)) {
            try {
                HttpClient client = HttpClient.newBuilder()
                        .connectTimeout(Duration.ofSeconds(5))
                        .build();
                HttpRequest request = HttpRequest.newBuilder(
                                URI.create(stripTrailingSlash(config.getWorkerBaseUrl()) + "/healthz"))
                        .timeout(Duration.ofSeconds(8))
                        .GET()
                        .build();
                HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() != 200) {
                    throw new IllegalStateException("HTTP " + response.statusCode());
                }
                JsonNode node = objectMapper.readTree(response.body());
                if (!node.path("ok").asBoolean(false)) {
                    throw new IllegalStateException("Worker 健康检查返回异常");
                }
                botUsername = node.path("bot").asText(null);
                health = StorageConfigEntity.HEALTH_UP;
                message = "连接正常" + (botUsername != null ? "（Bot: @" + botUsername + "）" : "");
            } catch (Exception e) {
                health = StorageConfigEntity.HEALTH_DOWN;
                message = "连接失败: " + rootMessage(e);
                log.warn("[Storage] 配置连接测试失败: id={}", id, e);
            }
        } else {
            try {
                headBucketByProvider(providerType, config);
                health = StorageConfigEntity.HEALTH_UP;
                message = "连接正常（provider: " + providerType + "）";
            } catch (BusinessException e) {
                health = StorageConfigEntity.HEALTH_DOWN;
                message = "连接失败: " + e.getMessage();
            } catch (Exception e) {
                health = StorageConfigEntity.HEALTH_DOWN;
                message = "连接失败: " + rootMessage(e);
                log.warn("[Storage] 存储连接测试失败: id={}, provider={}", id, providerType, e);
            }
        }
        LocalDateTime testedAt = LocalDateTime.now(java.time.ZoneOffset.UTC);
        int updated = configMapper.update(
                null,
                new LambdaUpdateWrapper<StorageConfigEntity>()
                        .eq(StorageConfigEntity::getId, id)
                        .eq(StorageConfigEntity::getProviderType, config.getProviderType())
                        .eq(StorageConfigEntity::getStatus, config.getStatus())
                        .eq(
                                config.getConfigVersion() != null,
                                StorageConfigEntity::getConfigVersion,
                                config.getConfigVersion())
                        .isNull(config.getConfigVersion() == null, StorageConfigEntity::getConfigVersion)
                        .eq(
                                config.getProviderOptions() != null,
                                StorageConfigEntity::getProviderOptions,
                                config.getProviderOptions())
                        .isNull(config.getProviderOptions() == null, StorageConfigEntity::getProviderOptions)
                        .eq(
                                config.getWorkerBaseUrl() != null,
                                StorageConfigEntity::getWorkerBaseUrl,
                                config.getWorkerBaseUrl())
                        .isNull(config.getWorkerBaseUrl() == null, StorageConfigEntity::getWorkerBaseUrl)
                        .set(StorageConfigEntity::getHealthStatus, health)
                        .set(StorageConfigEntity::getLastTestTime, testedAt)
                        .set(StorageConfigEntity::getLastTestMessage, message)
                        .set(StorageConfigEntity::getUpdateBy, operator)
                        .set(StorageConfigEntity::getUpdateTime, testedAt));
        if (updated != 1) throw BusinessException.of("存储配置已变化，请重新测试");
        configCache.evictAll();
        auditService.record("CONFIG_TEST", "USER", operator, "CONFIG", String.valueOf(id), message, health);
        return new StorageDtos.ConfigTestResp(health, message, botUsername);
    }

    /** 按 Provider 分派桶级只读连接测试 */
    private void headBucketByProvider(String providerType, StorageConfigEntity config) {
        if (ProviderSupport.isS3Family(providerType)) {
            s3ObjectService.headBucket(config);
        } else if (StorageConfigEntity.PROVIDER_COS.equals(providerType)) {
            cosApiService.headBucket(config);
        } else if (StorageConfigEntity.PROVIDER_OSS.equals(providerType)) {
            ossApiService.headBucket(config);
        } else if (StorageConfigEntity.PROVIDER_UPYUN.equals(providerType)) {
            upyunApiService.headBucket(config);
        } else {
            throw new BusinessException("COMMON002", "不支持的存储类型: " + providerType);
        }
    }

    /** 归一化 Provider 类型（缺省 TELEGRAM，非法值拒绝） */
    public String normalizeProvider(String providerType) {
        if (providerType == null || providerType.isBlank()) {
            return StorageConfigEntity.PROVIDER_TELEGRAM;
        }
        String type = providerType.trim().toUpperCase();
        if (!ProviderSupport.isKnown(type)) {
            throw new BusinessException("COMMON002", "不支持的存储类型: " + providerType);
        }
        return type;
    }

    /**
     * 校验并归一化 provider_options：TELEGRAM 清空；
     * S3 系（R2/S3/七牛）校验 S3 必填项，COS/OSS/UPYUN 校验各自必填项；
     * 密钥字段（secretAccessKey/secretKey/accessKeySecret/password）为空或打码值时沿用已存值。
     */
    private String validateAndNormalizeOptions(
            String providerType, java.util.Map<String, String> options, StorageConfigEntity existing) {
        if (StorageConfigEntity.PROVIDER_TELEGRAM.equals(providerType)) {
            return null;
        }
        java.util.Map<String, String> merged = new java.util.HashMap<>();
        if (existing != null
                && existing.getProviderOptions() != null
                && !existing.getProviderOptions().isBlank()) {
            try {
                JsonNode old = objectMapper.readTree(existing.getProviderOptions());
                old.propertyNames().forEach(n -> merged.put(n, old.path(n).asText(null)));
            } catch (Exception ignored) {
                // 故意忽略：存量 provider_options 非合法 JSON 时跳过，仅保留本次传入的值
            }
        }
        if (options != null) {
            options.forEach((k, v) -> {
                if (v != null && !v.isBlank()) {
                    merged.put(k, v.trim());
                }
            });
        }
        // 出参统一把敏感扩展键打码为 ******；编辑回传打码值时沿用存量值，不能把打码串当真实凭据落库。
        for (String maskedField : merged.entrySet().stream()
                .filter(e -> "******".equals(e.getValue()))
                .map(java.util.Map.Entry::getKey)
                .toList()) {
            String oldValue = oldOption(existing, maskedField);
            if (oldValue != null && !oldValue.isBlank()) {
                merged.put(maskedField, oldValue);
            } else {
                merged.remove(maskedField);
            }
        }
        // 各 Provider 的密钥字段：空/打码时沿用已存值（新建时必须提供）
        String secretField = secretFieldOf(providerType);
        String secret = secretField == null ? "" : merged.get(secretField);
        if (secretField != null && (secret == null || secret.isBlank() || "******".equals(secret))) {
            if (existing == null) {
                throw new BusinessException("STORAGE024");
            }
            String oldSecret = oldOption(existing, secretField);
            if (oldSecret == null || oldSecret.isBlank()) {
                throw new BusinessException("STORAGE024");
            }
            merged.put(secretField, oldSecret);
        }
        // UPYUN 的 tokenKey 是可选密钥：打码或留空时沿用已存值（未配置则保持未配置）
        if (StorageConfigEntity.PROVIDER_UPYUN.equals(providerType)) {
            String tokenKey = merged.get("tokenKey");
            if ("******".equals(tokenKey)) {
                String oldTokenKey = oldOption(existing, "tokenKey");
                if (oldTokenKey != null && !oldTokenKey.isBlank()) {
                    merged.put("tokenKey", oldTokenKey);
                } else {
                    merged.remove("tokenKey");
                }
            }
        }
        StorageConfigEntity probe = new StorageConfigEntity();
        probe.setProviderType(providerType);
        try {
            probe.setProviderOptions(objectMapper.writeValueAsString(merged));
        } catch (Exception e) {
            throw new BusinessException("COMMON002", "provider_options 序列化失败");
        }
        optionsProbe(providerType, probe); // 触发必填校验（STORAGE024/COMMON002）
        return probe.getProviderOptions();
    }

    /** Provider → 密钥字段名（无密钥返回 null） */
    private String secretFieldOf(String providerType) {
        if (ProviderSupport.isS3Family(providerType)) {
            return "secretAccessKey";
        }
        if (StorageConfigEntity.PROVIDER_COS.equals(providerType)) {
            return "secretKey";
        }
        if (StorageConfigEntity.PROVIDER_OSS.equals(providerType)) {
            return "accessKeySecret";
        }
        if (StorageConfigEntity.PROVIDER_UPYUN.equals(providerType)) {
            return "password";
        }
        return null;
    }

    /** 按 Provider 调用对应适配服务校验 provider_options 必填项 */
    private void optionsProbe(String providerType, StorageConfigEntity probe) {
        if (ProviderSupport.isS3Family(providerType)) {
            s3ObjectService.optionsOf(probe);
        } else if (StorageConfigEntity.PROVIDER_COS.equals(providerType)) {
            cosApiService.optionsOf(probe);
        } else if (StorageConfigEntity.PROVIDER_OSS.equals(providerType)) {
            ossApiService.optionsOf(probe);
        } else if (StorageConfigEntity.PROVIDER_UPYUN.equals(providerType)) {
            upyunApiService.optionsOf(probe);
        }
    }

    private String oldOption(StorageConfigEntity existing, String field) {
        try {
            return objectMapper
                    .readTree(existing.getProviderOptions())
                    .path(field)
                    .asText(null);
        } catch (Exception e) {
            return null;
        }
    }

    /** 接口出参打码：密钥字段永不回传前端（secretAccessKey/secretKey/accessKeySecret/password） */
    private StorageConfigEntity redactSecret(StorageConfigEntity config) {
        if (config.getProviderOptions() != null && !config.getProviderOptions().isBlank()) {
            try {
                JsonNode node = objectMapper.readTree(config.getProviderOptions());
                // 不只按已知字段名打码：provider_options 允许扩展键，任何名称含 secret/credential、
                // 以 password/token 结尾或等于 tokenKey 的键都必须视为凭据；对象/数组嵌套同样递归，
                // 避免新增 Provider 或分组扩展时漏脱敏。
                if (redactSensitiveNodes(node)) {
                    config.setProviderOptions(objectMapper.writeValueAsString(node));
                }
            } catch (Exception e) {
                // 凭据边界必须 fail-closed：provider_options 损坏时无法可靠打码，
                // 宁可让前端看到空配置并提示重新保存，也不能把可能含密钥的原始 JSON 返回。
                log.warn("[Storage] 配置 provider_options 无法解析，已隐藏出参: configId={}", config.getId());
                config.setProviderOptions(null);
            }
        }
        return config;
    }

    private boolean redactSensitiveNodes(JsonNode node) {
        boolean changed = false;
        if (node instanceof tools.jackson.databind.node.ObjectNode objectNode) {
            var names = objectNode.propertyNames().iterator();
            while (names.hasNext()) {
                String field = names.next();
                JsonNode value = objectNode.get(field);
                if (isSensitiveOption(field) && value != null && !value.isNull()) {
                    objectNode.put(field, "******");
                    changed = true;
                } else if (value != null && redactSensitiveNodes(value)) {
                    changed = true;
                }
            }
        } else if (node instanceof tools.jackson.databind.node.ArrayNode arrayNode) {
            for (JsonNode child : arrayNode) {
                if (redactSensitiveNodes(child)) {
                    changed = true;
                }
            }
        }
        return changed;
    }

    static boolean isSensitiveOption(String field) {
        if (field == null) {
            return false;
        }
        String normalized = field.toLowerCase(java.util.Locale.ROOT);
        // secretId 等以 id 结尾的是公开凭据标识，不是密钥；保留可见性供后台编辑/更新。
        if (normalized.endsWith("id")) {
            return false;
        }
        return normalized.contains("secret")
                || normalized.contains("credential")
                || normalized.contains("privatekey")
                || normalized.endsWith("apikey")
                || normalized.endsWith("password")
                || normalized.endsWith("token")
                || normalized.equals("tokenkey");
    }

    /**
     * 接口出参总入口：CUSTOM_HTTP 返回安全摘要副本（{@code provider_options} 是凭据信封，
     * 连摘要都不外泄），其余 Provider 沿用字段打码。
     */
    private StorageConfigEntity safeForOutput(StorageConfigEntity config) {
        String type = config.getProviderType();
        if (type == null || !StorageConfigEntity.PROVIDER_CUSTOM_HTTP.equalsIgnoreCase(type.trim())) {
            return redactSecret(config);
        }
        StorageConfigEntity safe = new StorageConfigEntity();
        safe.setId(config.getId());
        safe.setName(config.getName());
        safe.setProviderType(config.getProviderType());
        safe.setStatus(config.getStatus());
        safe.setConfigVersion(config.getConfigVersion());
        safe.setIsDefault(config.getIsDefault());
        safe.setHealthStatus(config.getHealthStatus());
        safe.setLastTestTime(config.getLastTestTime());
        safe.setLastTestMessage(config.getLastTestMessage());
        safe.setRemark(config.getRemark());
        safe.setCreateBy(config.getCreateBy());
        safe.setCreateTime(config.getCreateTime());
        safe.setUpdateBy(config.getUpdateBy());
        safe.setUpdateTime(config.getUpdateTime());
        return safe;
    }

    /** 旧七家专属入口（create/update/test/default/delete）：CUSTOM_HTTP 一律 STORAGE039，改走新渠道服务 */
    private static void requireLegacyProvider(StorageConfigEntity config) {
        requireLegacyProviderType(config.getProviderType());
    }

    /** 同上，入参为请求体里的原始 providerType（create 时还没有实体） */
    private static void requireLegacyProviderType(String providerType) {
        if (providerType != null && StorageConfigEntity.PROVIDER_CUSTOM_HTTP.equalsIgnoreCase(providerType.trim())) {
            throw new BusinessException("STORAGE039");
        }
    }

    private void validateTelegram(String chatId, String workerBaseUrl) {
        if (chatId == null || chatId.isBlank() || !chatId.trim().matches("^-?\\d+$|^@\\w{4,64}$")) {
            throw new BusinessException("COMMON002", "Chat ID 必须为数字频道/群 ID 或 @频道名");
        }
        if (workerBaseUrl == null || !workerBaseUrl.trim().matches("^https?://[\\w.-]+(:\\d+)?$")) {
            throw new BusinessException("COMMON002", "Worker 地址必须为合法的 http(s) 地址");
        }
    }

    private String rootMessage(Exception e) {
        Throwable t = e;
        while (t.getCause() != null) {
            t = t.getCause();
        }
        return t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
    }

    private String stripTrailingSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }
}
