package com.astral.storage.service;

import com.astral.common.exception.BusinessException;
import com.astral.storage.config.StorageProperties;
import com.astral.storage.dto.StorageDtos;
import com.astral.storage.entity.StorageConfigEntity;
import com.astral.storage.entity.StorageFileEntity;
import com.astral.storage.entity.StorageFolderEntity;
import com.astral.storage.entity.StorageTaskEntity;
import com.astral.storage.mapper.StorageFileMapper;
import com.astral.storage.mapper.StorageTaskMapper;
import com.astral.storage.security.StorageUrlSigner;
import com.astral.storage.security.UploadTicketService;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 存储文件服务
 * <p>
 * TELEGRAM：Worker 直连架构——上传回调登记 Telegram 定位元数据，下载 URL 由 Astral 签名、
 * Worker 校验并回源 Telegram；删除立即硬删库行，远端消息经任务表由 Worker 拉取执行 deleteMessage 后确认。
 * 对象存储系（R2/S3/七牛/COS/OSS/UPYUN）：浏览器直传后回执登记（服务端 HEAD 确认），
 * 下载走各 Provider 预签名 URL，删除立即硬删库行，远端对象由 StorageRemoteDeleteService 异步清理、
 * 失败仅后端留痕（审计+日志），不向用户回传。
 * Astral 全程不接触文件正文。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class StorageFileService {

    private static final String TABLE = "sys_storage_file";
    private static final String TASK_TABLE = "sys_storage_task";
    private static final int MAX_DELETE_RETRY = 5;

    /** 校验用 HTTP 连接超时（秒）：避免 Provider/Worker 卡死时回执请求无限挂起 */
    private static final long VERIFY_CONNECT_TIMEOUT_SECONDS = 5;

    /** 校验用 HTTP 单次请求超时（秒） */
    private static final long VERIFY_REQUEST_TIMEOUT_SECONDS = 15;

    /**
     * 内容校验最多读入内存的字节数。
     * <p>magic 识别只需要文件头，像素校验只需图像元信息，都不需要整幅图。
     * 这里给一个远大于正常图片的硬上限，既是流式读取的边界，也避免校验本身成为内存放大器。</p>
     */
    private static final int MAX_VERIFY_BYTES = 8 * 1024 * 1024;

    /** 图片 magic 识别所需的文件头长度 */
    private static final int MAGIC_HEAD_BYTES = 4096;

    private final StorageFileMapper fileMapper;
    private final StorageTaskMapper taskMapper;
    /** 服务端内部配置读取走共享缓存（StorageConfigCache），配置写入由 StorageConfigService 统一失效 */
    private final StorageConfigCache configCache;

    private final StorageFolderService folderService;
    private final StorageAuditService auditService;
    private final UploadTicketService ticketService;
    private final UploadPolicyService policyService;
    private final StorageUrlSigner urlSigner;
    private final S3ObjectService s3ObjectService;
    private final CosApiService cosApiService;
    private final OssApiService ossApiService;
    private final UpyunApiService upyunApiService;
    /** 远端对象删除（删除类远端操作唯一实现）：用户删除异步尽力而为，失败仅后端留痕 */
    private final StorageRemoteDeleteService remoteDeleteService;

    private final StorageProperties properties;
    private final ObjectMapper objectMapper;
    private final WorkerCachePurgeService workerCachePurgeService;

    /**
     * 内容校验专用 HTTP 客户端。
     * <p>必须显式设置连接超时：默认值依赖系统属性，未配置时行为等同于「无限等待」，
     * 一旦 Provider/Worker 不回包，回执线程会一直挂着（接口不返回、连接与内存不释放）。</p>
     */
    private static final java.net.http.HttpClient VERIFY_HTTP_CLIENT = java.net.http.HttpClient.newBuilder()
            .connectTimeout(java.time.Duration.ofSeconds(VERIFY_CONNECT_TIMEOUT_SECONDS))
            // 预签名 URL 指向的对象读取只允许直连 200/206：跟随 3xx 会把带签名的请求（部分
            // Provider 把签名放在 query）转发到任意 Location，也会让 302 落地页正文冒充文件内容。
            .followRedirects(java.net.http.HttpClient.Redirect.NEVER)
            .build();

    // ==================== 查询 ====================

    /** 任务分页（管理端：远端删除补偿等） */
    public Page<StorageTaskEntity> pageTasks(long current, long size) {
        return taskMapper.selectPage(
                new Page<>(current, size),
                new LambdaQueryWrapper<StorageTaskEntity>().orderByDesc(StorageTaskEntity::getCreateTime));
    }

    public Page<StorageFileEntity> pageForAdmin(long current, long size, Long folderId, String keyword) {
        LambdaQueryWrapper<StorageFileEntity> wrapper = new LambdaQueryWrapper<StorageFileEntity>()
                .ne(StorageFileEntity::getUploaderType, JobArtifactStorageBridge.UPLOADER_TYPE);
        if (folderId != null) {
            wrapper.eq(StorageFileEntity::getFolderId, folderId);
        }
        if (keyword != null && !keyword.isBlank()) {
            wrapper.like(StorageFileEntity::getOriginalName, keyword.trim());
        }
        wrapper.orderByDesc(StorageFileEntity::getCreateTime);
        Page<StorageFileEntity> page = fileMapper.selectPage(new Page<>(current, size), wrapper);
        // 内部 provider locator（Telegram file_id / 对象键等）不属于管理端文件列表契约
        page.getRecords().forEach(f -> f.setProviderLocatorJson(null));
        return page;
    }

    public Page<StorageFileEntity> pageFolderFiles(Long folderId, String userId, long current, long size) {
        folderService.requirePermission(userId, folderId, "READ");
        Page<StorageFileEntity> page = fileMapper.selectPage(
                new Page<>(current, size),
                new LambdaQueryWrapper<StorageFileEntity>()
                        .eq(StorageFileEntity::getFolderId, folderId)
                        .ne(StorageFileEntity::getUploaderType, JobArtifactStorageBridge.UPLOADER_TYPE)
                        .ne(StorageFileEntity::getStatus, StorageFileEntity.STATUS_DELETED)
                        .orderByDesc(StorageFileEntity::getCreateTime));
        // 与 pageForAdmin 同边界：内部 provider locator 永不进入任何列表响应。
        page.getRecords().forEach(f -> f.setProviderLocatorJson(null));
        return page;
    }

    public StorageFileEntity getByPublicId(String publicId) {
        StorageFileEntity file = fileMapper.selectOne(new LambdaQueryWrapper<StorageFileEntity>()
                .eq(StorageFileEntity::getPublicId, publicId)
                .last("LIMIT 1"));
        if (file == null) {
            throw new BusinessException("STORAGE016");
        }
        return requireGenericLifecycle(file);
    }

    private static StorageFileEntity requireGenericLifecycle(StorageFileEntity file) {
        if (JobArtifactStorageBridge.UPLOADER_TYPE.equals(file.getUploaderType())) {
            throw new BusinessException("ARTIFACT_OWNER_ACTION_REQUIRED");
        }
        return file;
    }

    /** 按上传凭证 ID 查文件（Qt 业务 complete 阶段使用）：上传者本人或持文件夹 READ 权限 */
    public StorageFileEntity getByUploadId(String uploadId, String userId) {
        if (uploadId == null || uploadId.isBlank()) {
            throw new BusinessException("STORAGE008");
        }
        StorageFileEntity file = fileMapper.selectOne(new LambdaQueryWrapper<StorageFileEntity>()
                .eq(StorageFileEntity::getUploadId, uploadId)
                .last("LIMIT 1"));
        if (file == null || StorageFileEntity.STATUS_DELETED.equals(file.getStatus())) {
            throw new BusinessException("STORAGE016");
        }
        requireGenericLifecycle(file);
        boolean uploader = userId != null && userId.equals(file.getUploaderId());
        if (!uploader) {
            folderService.requirePermission(userId, file.getFolderId(), "READ");
        }
        return file;
    }

    // ==================== 上传回调登记 ====================

    /**
     * Worker 上传回调：校验凭证上下文后登记文件元数据（幂等，upload_id 唯一）。
     * 文件正文已在 Worker 中流转，Astral 只保存 Telegram 定位信息。
     */
    @Transactional(rollbackFor = Exception.class)
    public StorageFileEntity registerFromCallback(StorageDtos.WorkerCallbackReq req) {
        if (req.uploadId() == null || req.uploadId().isBlank()) {
            throw new BusinessException("STORAGE008");
        }
        // 快速幂等读取不要求仍有效的 Redis 票据；未登记时先取得目录与配额锁，再锁 uploadId。
        StorageFileEntity replay = fileMapper.selectOne(new LambdaQueryWrapper<StorageFileEntity>()
                .eq(StorageFileEntity::getUploadId, req.uploadId())
                .last("LIMIT 1"));
        if (replay != null) {
            requireGenericLifecycle(replay);
            ticketService.receiveReplay(replay, req);
            fileMapper.lockUploadKey("storage-upload:" + req.uploadId());
            return getByUploadId(req.uploadId(), replay.getUploaderId());
        }
        JsonNode ticket = ticketService.getPayload(req.uploadId());
        // Store the remote fact in a separate transaction before any registration lock or local rejection.
        var receipt = ticketService.receiveCallback(ticket, req);
        if (receipt.committed()) {
            fileMapper.lockUploadKey("storage-upload:" + req.uploadId());
            return getByUploadId(req.uploadId(), ticket.path("uploaderId").asText(null));
        }
        req = receipt.request();
        try {
            ticketService.validateCallback(req.uploadId(), req.sizeBytes(), req.contentType());
        } catch (BusinessException e) {
            ticketService.rejectReceipt(ticket, req);
            throw e;
        }
        long folderId = ticketService.folderIdOf(ticket);
        fileMapper.lockUploadKey(StorageFolderService.securityLockKey(folderId));
        fileMapper.lockUploadKey(
                "storage-quota:" + folderId + ":" + ticket.path("uploaderId").asText(null));
        // 先取事务级咨询锁：幂等判断（查→插）必须在锁内，否则并发重复回调两个事务
        // 都会读到「不存在」而各插一行。表上 uq_storage_file_upload 唯一索引是最后一道防线。
        fileMapper.lockUploadKey("storage-upload:" + req.uploadId());
        // 幂等：同一 uploadId 重复回调返回已有记录
        StorageFileEntity existing = fileMapper.selectOne(new LambdaQueryWrapper<StorageFileEntity>()
                .eq(StorageFileEntity::getUploadId, req.uploadId())
                .last("LIMIT 1"));
        if (existing != null) {
            return requireGenericLifecycle(existing);
        }

        if (req.telegramFileId() == null
                || req.telegramFileId().isBlank()
                || req.messageId() == null
                || req.messageId().isBlank()) {
            throw new BusinessException("STORAGE011", "缺少 Telegram 定位信息");
        }

        StorageFolderEntity folder = requireEnabledFolder(folderId);
        UploadPolicyService.PolicySpec policy = policyService.resolve(folder);
        boolean adminExempt = ticket.path("adminExempt").asBoolean(false);
        if (!adminExempt) {
            // 登记时配额复查（签发与登记之间的窗口；FAILED 行不计入，见 UploadPolicyService）
            policyService.checkDailyQuota(
                    folder, policy, ticket.path("uploaderId").asText(null));
        }
        String publicId = UUID.randomUUID().toString().replace("-", "");
        StorageFileEntity file = new StorageFileEntity();
        file.setPublicId(publicId);
        file.setUploadId(req.uploadId());
        file.setFolderId(folderId);
        file.setStorageConfigId(ticket.path("configId").asLong());
        file.setProviderType("TELEGRAM");
        file.setProviderLocatorJson(buildLocator(ticket.path("chatId").asText(), req, publicId));
        file.setOriginalName(sanitizeName(req.fileName()));
        file.setContentType(normalizeMime(req.contentType()));
        file.setSizeBytes(req.sizeBytes());
        file.setContentVersion(1L);
        file.setVisibility(policy.forceVisibility() != null ? policy.forceVisibility() : folder.getVisibility());
        file.setStatus(StorageFileEntity.STATUS_AVAILABLE);
        file.setUploaderType("WORKER");
        file.setUploaderId(ticket.path("uploaderId").asText(null));
        fileMapper.insert(file);
        policyService.recordLegacy(file, adminExempt);
        ticketService.committed(file);
        auditService.record(
                "FILE_UPLOAD",
                "WORKER",
                req.uploadId(),
                "FILE",
                file.getPublicId(),
                file.getOriginalName() + " " + req.sizeBytes() + "B",
                "OK");
        log.info("[Storage] 上传登记完成: publicId={}, folderId={}, size={}", file.getPublicId(), folderId, req.sizeBytes());
        return file;
    }

    /**
     * 浏览器直传对象存储完成后的回执登记：校验凭证上下文与操作者、HEAD 对象确认真实存在，
     * 然后以签发凭证时生成的 publicId/对象键落库（幂等，upload_id 唯一）。
     *
     * @param clientIp 登记来源 IP（由调用方经 {@code ClientIp.resolve} 按可信代理解析），仅本路径落库
     */
    @Transactional(rollbackFor = Exception.class)
    public StorageFileEntity registerFromBrowser(String uploadId, String userId, String clientIp) {
        if (uploadId == null || uploadId.isBlank()) {
            throw new BusinessException("STORAGE008");
        }
        StorageFileEntity replay = fileMapper.selectOne(new LambdaQueryWrapper<StorageFileEntity>()
                .eq(StorageFileEntity::getUploadId, uploadId)
                .last("LIMIT 1"));
        if (replay != null) {
            requireGenericLifecycle(replay);
            fileMapper.lockUploadKey("storage-upload:" + uploadId);
            if (userId == null || !userId.equals(replay.getUploaderId())) throw new BusinessException("STORAGE013");
            return getByUploadId(uploadId, userId);
        }
        JsonNode ticket = ticketService.getPayload(uploadId);
        String ticketUploader = ticket.path("uploaderId").asText(null);
        if (userId == null || !userId.equals(ticketUploader)) throw new BusinessException("STORAGE013");
        long folderId = ticketService.folderIdOf(ticket);
        fileMapper.lockUploadKey(StorageFolderService.securityLockKey(folderId));
        fileMapper.lockUploadKey("storage-quota:" + folderId + ":" + ticketUploader);
        // 同 registerFromCallback：幂等判断在事务级咨询锁内执行，消除「先查后插」竞态
        fileMapper.lockUploadKey("storage-upload:" + uploadId);
        // 幂等：同一 uploadId 重复回执返回已有记录
        StorageFileEntity existing = fileMapper.selectOne(new LambdaQueryWrapper<StorageFileEntity>()
                .eq(StorageFileEntity::getUploadId, uploadId)
                .last("LIMIT 1"));
        if (existing != null) {
            // 幂等返回也必须是上传者本人：否则知道 uploadId 的他人可读到文件元数据/归属。
            if (userId == null || !userId.equals(existing.getUploaderId())) {
                throw new BusinessException("STORAGE013");
            }
            return requireGenericLifecycle(existing);
        }
        if (userId == null || !userId.equals(ticketUploader)) {
            throw new BusinessException("STORAGE013");
        }
        if (ticketService.wasCommitted(uploadId)) throw new BusinessException("STORAGE016");
        String providerType = ticket.path("providerType").asText("");
        if (!ProviderSupport.isRegisterFamily(providerType)) {
            throw new BusinessException("STORAGE019", "TELEGRAM 上传由 Worker 回调登记，无需浏览器回执");
        }
        StorageFolderEntity folder = requireEnabledFolder(folderId);
        UploadPolicyService.PolicySpec policy = policyService.resolve(folder);
        boolean adminExempt = ticket.path("adminExempt").asBoolean(false);
        if (!adminExempt) {
            // 登记时配额复查（签发与登记之间的窗口；FAILED 行不计入，见 UploadPolicyService）
            policyService.checkDailyQuota(folder, policy, ticketUploader);
        }
        StorageConfigEntity config = configCache.getById(ticket.path("configId").asLong());
        if (config == null || !StorageConfigEntity.STATUS_ENABLED.equals(config.getStatus())) {
            throw new BusinessException("STORAGE002");
        }
        String objectKey = ticket.path("objectKey").asText(null);
        if (objectKey == null || objectKey.isBlank()) {
            throw new BusinessException("STORAGE009");
        }
        long sizeBytes = headObjectByProvider(providerType, config, objectKey);
        if (sizeBytes < 0) {
            throw new BusinessException("STORAGE009");
        }
        long maxSize = ticket.path("maxSize").asLong(properties.getMaxFileSizeBytes());
        if (sizeBytes > maxSize) {
            throw new BusinessException("STORAGE006");
        }

        String publicId = ticket.path("publicId").asText(null);
        if (publicId == null || publicId.isBlank()) {
            publicId = UUID.randomUUID().toString().replace("-", "");
        }
        StorageFileEntity file = new StorageFileEntity();
        file.setPublicId(publicId);
        file.setUploadId(uploadId);
        file.setFolderId(folderId);
        file.setStorageConfigId(config.getId());
        file.setProviderType(providerType);
        file.setProviderLocatorJson(buildObjectLocator(providerType, config, objectKey, publicId));
        file.setOriginalName(sanitizeName(ticket.path("fileName").asText("")));
        file.setContentType(normalizeMime(ticket.path("mime").asText("application/octet-stream")));
        file.setSizeBytes(sizeBytes);
        file.setContentVersion(1L);
        file.setVisibility(policy.forceVisibility() != null ? policy.forceVisibility() : folder.getVisibility());
        file.setStatus(StorageFileEntity.STATUS_AVAILABLE);
        file.setUploaderType("BROWSER");
        file.setUploaderId(ticketUploader);
        file.setUploaderIp(clientIp);
        fileMapper.insert(file);
        policyService.recordLegacy(file, adminExempt);
        ticketService.committed(file);
        auditService.record(
                "FILE_UPLOAD",
                "BROWSER",
                uploadId,
                "FILE",
                file.getPublicId(),
                file.getOriginalName() + " " + sizeBytes + "B provider=" + providerType,
                "OK");
        log.info(
                "[Storage] 直传登记完成: publicId={}, provider={}, folderId={}, size={}",
                file.getPublicId(),
                providerType,
                folderId,
                sizeBytes);
        return file;
    }

    // ==================== 登记后内容验证（UPDATE_DESIGN.md §3.3 ③） ====================

    /**
     * 按文件夹策略 verifyContent 对已登记文件做内容验证（magic / full）。
     * <p>必须在登记事务提交后调用（本方法含网络 I/O，不进事务）；
     * 验证失败：删除远端对象（TELEGRAM 走删除任务）+ 登记行置 FAILED + 抛 STORAGE033，
     * FAILED 行不消耗每日配额（UploadPolicyService 计数排除）。</p>
     */
    public void verifyContentAfterRegistration(String publicId) {
        StorageFileEntity file = getByPublicId(publicId);
        if (!StorageFileEntity.STATUS_AVAILABLE.equals(file.getStatus())) {
            return;
        }
        UploadPolicyService.PolicySpec policy = policyService.resolve(folderService.getById(file.getFolderId()));
        String level = policy.verifyContent();
        if (UploadPolicyService.VERIFY_NONE.equals(level)) {
            return;
        }
        try {
            boolean full = UploadPolicyService.VERIFY_FULL.equals(level);
            // full 校验也带上硬上限：magic 只需文件头、像素校验只需元信息，都不需要整幅图，
            // 旧实现传 -1 会 readNBytes(Integer.MAX_VALUE) 把整个对象读进堆。
            // 一律按文件头读取，与 full / magic 无关：magic 识别与 SVG 检测都只依赖前若干字节。
            byte[] head = fetchContentBytes(file, full ? MAX_VERIFY_BYTES : MAGIC_HEAD_BYTES);
            String declared =
                    file.getContentType() == null ? "" : file.getContentType().toLowerCase();
            // SVG 是 XML 文档，可内联脚本：即便登记类型写成 image/svg+xml 也不放行
            // （Worker 侧同样把 svg 排除在内联白名单外，两处都挡，避免只靠一层）。
            if (declared.startsWith("image/svg") || looksLikeSvg(head)) {
                throw new BusinessException("STORAGE033", "不支持 SVG 类型的图片");
            }
            String actual = detectImageMime(head);
            if (actual == null) {
                // 非图片内容不在内置 magic 识别范围内：仅当登记类型声称是图片时才判失败
                if (declared.startsWith("image/")) {
                    throw new BusinessException("STORAGE033", "内容与图片类型不符");
                }
                return;
            }
            if (!actual.equals(declared)) {
                throw new BusinessException("STORAGE033", "实际内容 " + actual + " 与登记类型 " + declared + " 不符");
            }
            if (full && policy.maxPixels() != null && ("image/png".equals(actual) || "image/jpeg".equals(actual))) {
                // WebP 无 JDK 内置解码器，magic 已核对，像素校验跳过（PNG/JPEG 才做）
                // 只读图像元信息、不整幅解码：否则「小文件 + 巨型画布」的构造图（解压炸弹）
                // 会先把像素数据解出来占满堆，像素上限形同虚设。
                long pixels = readPixelCount(head);
                if (pixels > policy.maxPixels()) {
                    throw new BusinessException("STORAGE033", "图片像素数超过上限");
                }
            }
        } catch (BusinessException e) {
            markVerificationFailed(file);
            throw e;
        } catch (Exception e) {
            log.warn("[Storage] 内容验证失败: publicId={}, {}", publicId, e.getMessage());
            markVerificationFailed(file);
            throw new BusinessException("STORAGE033", "内容下载或解码失败");
        }
    }

    /** 验证失败处置：删远端对象（TELEGRAM 转删除任务）+ 登记行置 FAILED */
    private void markVerificationFailed(StorageFileEntity file) {
        if (!policyService.rejectLegacyFile(file.getId())) {
            log.info("[Storage] 内容验证失败时文件状态已变化，跳过回写: publicId={}", file.getPublicId());
            return;
        }
        try {
            String providerType = providerTypeOf(file);
            if (ProviderSupport.isServerManagedFamily(providerType)) {
                StorageConfigEntity config = configCache.getById(file.getStorageConfigId());
                if (config != null) {
                    remoteDeleteService.deleteObject(providerType, config, locatorKey(file));
                }
            } else if (StorageConfigEntity.PROVIDER_TELEGRAM.equals(providerType)) {
                // TELEGRAM：远端删除走既有任务机制（CUSTOM_HTTP 无远端删除接口，不投任务表）
                StorageTaskEntity task = new StorageTaskEntity();
                task.setTaskType(StorageTaskEntity.TYPE_DELETE_REMOTE);
                task.setFileId(file.getId());
                task.setPayloadJson(file.getProviderLocatorJson() == null ? "{}" : file.getProviderLocatorJson());
                task.setRetryCount(0);
                task.setStatus(StorageTaskEntity.STATUS_PENDING);
                taskMapper.insert(task);
            }
        } catch (Exception e) {
            log.warn("[Storage] 验证失败后的远端对象清理异常: publicId={}, {}", file.getPublicId(), e.getMessage());
        }
    }

    /** 拉取文件内容（limit>0 时按 Range 只取前缀；-1 全量，大小已被登记 HEAD 收口） */
    private byte[] fetchContentBytes(StorageFileEntity file, int limit) throws Exception {
        StorageConfigEntity config = configCache.getById(file.getStorageConfigId());
        if (config == null || !StorageConfigEntity.STATUS_ENABLED.equals(config.getStatus())) {
            throw new BusinessException("STORAGE002");
        }
        String providerType = providerTypeOf(file);
        String url;
        if (StorageConfigEntity.PROVIDER_TELEGRAM.equals(providerType)) {
            url = urlSigner.issue(config, file).url();
        } else if (ProviderSupport.isS3Family(providerType)) {
            url = s3ObjectService
                    .presignGet(config, locatorKey(file), properties.getDownloadUrlTtlSeconds())
                    .url();
        } else if (StorageConfigEntity.PROVIDER_COS.equals(providerType)) {
            url = cosApiService
                    .presignGet(config, locatorKey(file), properties.getDownloadUrlTtlSeconds())
                    .url();
        } else if (StorageConfigEntity.PROVIDER_OSS.equals(providerType)) {
            url = ossApiService
                    .presignGet(config, locatorKey(file), properties.getDownloadUrlTtlSeconds())
                    .url();
        } else if (StorageConfigEntity.PROVIDER_UPYUN.equals(providerType)) {
            url = upyunApiService
                    .downloadUrl(config, locatorKey(file), properties.getDownloadUrlTtlSeconds())
                    .url();
        } else {
            throw new BusinessException("STORAGE019", providerType);
        }
        var builder = java.net.http.HttpRequest.newBuilder(java.net.URI.create(url))
                .timeout(java.time.Duration.ofSeconds(VERIFY_REQUEST_TIMEOUT_SECONDS))
                .GET();
        if (limit > 0) {
            builder.header("Range", "bytes=0-" + (limit - 1));
        }
        var response =
                VERIFY_HTTP_CLIENT.send(builder.build(), java.net.http.HttpResponse.BodyHandlers.ofInputStream());
        try (var in = response.body()) {
            // 只接受 200/206：错误页、登录页或 3xx 响应体都不是文件内容。先判状态再读正文，
            // 避免把 4xx/5xx 的 HTML 当图片头做 magic 判定而误放行（或误判为内容不匹配）。
            int status = response.statusCode();
            if (status != 200 && status != 206) {
                throw new BusinessException("STORAGE033", "内容下载失败: HTTP " + status);
            }
            // limit <= 0 时也必须有上限，不能让校验把任意大小的对象读进堆
            return in.readNBytes(limit > 0 ? limit : MAX_VERIFY_BYTES);
        }
    }

    /**
     * 只读图像元信息，得到像素总数（不解码像素数据）。
     *
     * @param content 图片字节
     * @return 像素总数；无法识别格式/读取失败时返回 {@code -1}（调用方跳过像素校验，
     *         类型是否合法仍由 magic 结果决定，与旧实现「解码失败则不校验」的行为一致）
     */
    private static long readPixelCount(byte[] content) {
        try (javax.imageio.stream.ImageInputStream in =
                javax.imageio.ImageIO.createImageInputStream(new java.io.ByteArrayInputStream(content))) {
            if (in == null) {
                return -1;
            }
            java.util.Iterator<javax.imageio.ImageReader> readers = javax.imageio.ImageIO.getImageReaders(in);
            if (!readers.hasNext()) {
                return -1;
            }
            javax.imageio.ImageReader reader = readers.next();
            try {
                reader.setInput(in, true, true);
                return (long) reader.getWidth(0) * reader.getHeight(0);
            } finally {
                reader.dispose();
            }
        } catch (Exception e) {
            log.warn("[Storage] 读取图片元信息失败，跳过像素校验: {}", e.getMessage());
            return -1;
        }
    }

    /**
     * 是否为 SVG 内容（按前若干字节的 XML 根判断）。
     * <p>SVG 没有二进制 magic，只能看文本：跳过 BOM/声明/注释/DOCTYPE 后，
     * 首个元素是 {@code <svg} 即判定为 SVG。</p>
     */
    static boolean looksLikeSvg(byte[] head) {
        if (head == null || head.length == 0) {
            return false;
        }
        String text = new String(head, java.nio.charset.StandardCharsets.UTF_8)
                .replace("\uFEFF", "")
                .trim()
                .toLowerCase(java.util.Locale.ROOT);
        // 依次剥掉 XML 声明 / 注释 / DOCTYPE，直到看到真正的根元素
        while (true) {
            if (text.startsWith("<?xml")) {
                int end = text.indexOf("?>");
                if (end < 0) {
                    return false;
                }
                text = text.substring(end + 2).trim();
            } else if (text.startsWith("<!--")) {
                int end = text.indexOf("-->");
                if (end < 0) {
                    return false;
                }
                text = text.substring(end + 3).trim();
            } else if (text.startsWith("<!doctype")) {
                int end = text.indexOf('>');
                if (end < 0) {
                    return false;
                }
                text = text.substring(end + 1).trim();
            } else {
                break;
            }
        }
        return text.startsWith("<svg");
    }

    /** 内置图片 magic 识别（PNG/JPEG/GIF/WebP）；非图片返回 null */
    private String detectImageMime(byte[] head) {
        if (head == null || head.length < 12) {
            return null;
        }
        if ((head[0] & 0xFF) == 0x89 && head[1] == 'P' && head[2] == 'N' && head[3] == 'G') {
            return "image/png";
        }
        if ((head[0] & 0xFF) == 0xFF && (head[1] & 0xFF) == 0xD8 && (head[2] & 0xFF) == 0xFF) {
            return "image/jpeg";
        }
        if (head[0] == 'G' && head[1] == 'I' && head[2] == 'F') {
            return "image/gif";
        }
        if (head[0] == 'R'
                && head[1] == 'I'
                && head[2] == 'F'
                && head[3] == 'F'
                && head[8] == 'W'
                && head[9] == 'E'
                && head[10] == 'B'
                && head[11] == 'P') {
            return "image/webp";
        }
        return null;
    }

    // ==================== 下载 ====================

    /** 下载 URL（无豁免；供 APP 上传者完成类调用，见 QtMediaService） */
    public StorageDtos.DownloadUrlView issueDownloadUrl(String publicId, String userId) {
        return issueDownloadUrl(publicId, userId, false);
    }

    /**
     * 下载 URL。
     * @param adminExempt 持全权管理员豁免（对齐 StorageUserController.uploadTicket 先例）：
     *                   跳过文件夹 READ 权限门，否则 qt-media/avatar 等用户文件夹对 admin
     *                   无授权行时会报 STORAGE013。APP 上传者 / 常规用户传 false。
     */
    public StorageDtos.DownloadUrlView issueDownloadUrl(String publicId, String userId, boolean adminExempt) {
        StorageFileEntity file = getByPublicId(publicId);
        if (StorageFileEntity.STATUS_DELETED.equals(file.getStatus())) {
            throw new BusinessException("STORAGE021");
        }
        if (!StorageFileEntity.STATUS_AVAILABLE.equals(file.getStatus())) {
            throw new BusinessException("STORAGE016");
        }
        // 上传者本人或持文件夹 READ 权限（管理员豁免时跳过）
        boolean uploader = userId != null && userId.equals(file.getUploaderId());
        if (!uploader && !adminExempt) {
            folderService.requirePermission(userId, file.getFolderId(), "READ");
        }
        StorageConfigEntity config = configCache.getById(file.getStorageConfigId());
        if (config == null || !StorageConfigEntity.STATUS_ENABLED.equals(config.getStatus())) {
            throw new BusinessException("STORAGE002");
        }
        String providerType =
                config.getProviderType() == null ? StorageConfigEntity.PROVIDER_TELEGRAM : config.getProviderType();
        StorageDtos.DownloadUrlView view;
        if (ProviderSupport.isS3Family(providerType)) {
            S3ObjectService.PresignedUrl presigned =
                    s3ObjectService.presignGet(config, locatorKey(file), properties.getDownloadUrlTtlSeconds());
            view = new StorageDtos.DownloadUrlView(presigned.url(), presigned.expiresAtEpochSeconds());
        } else if (StorageConfigEntity.PROVIDER_COS.equals(providerType)) {
            CosApiService.PresignedUrl presigned =
                    cosApiService.presignGet(config, locatorKey(file), properties.getDownloadUrlTtlSeconds());
            view = new StorageDtos.DownloadUrlView(presigned.url(), presigned.expiresAtEpochSeconds());
        } else if (StorageConfigEntity.PROVIDER_OSS.equals(providerType)) {
            OssApiService.PresignedUrl presigned =
                    ossApiService.presignGet(config, locatorKey(file), properties.getDownloadUrlTtlSeconds());
            view = new StorageDtos.DownloadUrlView(presigned.url(), presigned.expiresAtEpochSeconds());
        } else if (StorageConfigEntity.PROVIDER_UPYUN.equals(providerType)) {
            view = upyunDownloadUrl(config, locatorKey(file));
        } else if (StorageConfigEntity.PROVIDER_CUSTOM_HTTP.equals(providerType)) {
            // 图床直链由上游托管、长期有效；expiresAt 仅按 TTL 占位满足临时链接语义
            view = new StorageDtos.DownloadUrlView(
                    customHttpUrl(file), System.currentTimeMillis() / 1000 + properties.getDownloadUrlTtlSeconds());
        } else {
            StorageUrlSigner.SignedUrl signed = urlSigner.issue(config, file);
            view = new StorageDtos.DownloadUrlView(signed.url(), signed.expiresAtEpochSeconds());
        }
        auditService.record("URL_ISSUE", "USER", userId, "FILE", publicId, "visibility=" + file.getVisibility(), "OK");
        return view;
    }

    /**
     * 永久公开链接（不携带过期签名）：
     * TELEGRAM → Worker /p/{publicId}/{contentVersion}（仅 PUBLIC 可访问，边缘长缓存）；
     * 对象存储系 → provider_options.publicBaseUrl + 对象键。
     * 仅 PUBLIC 可见文件可签发；私有点击会得到明确报错。
     */
    /** 永久公开链接（无豁免；供 APP 上传者完成类调用，见 QtMediaService） */
    public StorageDtos.PermanentUrlView issuePermanentUrl(String publicId, String userId) {
        return issuePermanentUrl(publicId, userId, false);
    }

    /**
     * 永久公开链接。
     * @param adminExempt 持全权管理员豁免（对齐 uploadTicket 先例）：跳过文件夹 READ 门，
     *                   否则 qt-media/avatar 等用户文件夹对 admin 无授权行会报 STORAGE013。
     */
    public StorageDtos.PermanentUrlView issuePermanentUrl(String publicId, String userId, boolean adminExempt) {
        StorageFileEntity file = getByPublicId(publicId);
        if (StorageFileEntity.STATUS_DELETED.equals(file.getStatus())) {
            throw new BusinessException("STORAGE021");
        }
        if (!StorageFileEntity.STATUS_AVAILABLE.equals(file.getStatus())) {
            throw new BusinessException("STORAGE016");
        }
        // 上传者本人或持文件夹 READ 权限（管理员豁免时跳过）
        boolean uploader = userId != null && userId.equals(file.getUploaderId());
        if (!uploader && !adminExempt) {
            folderService.requirePermission(userId, file.getFolderId(), "READ");
        }
        if (!StorageFileEntity.VISIBILITY_PUBLIC.equals(file.getVisibility())) {
            throw new BusinessException("STORAGE019", "永久链接仅对公开文件开放，请先将文件设为公开");
        }
        StorageConfigEntity config = configCache.getById(file.getStorageConfigId());
        if (config == null || !StorageConfigEntity.STATUS_ENABLED.equals(config.getStatus())) {
            throw new BusinessException("STORAGE002");
        }
        String url;
        String providerType =
                config.getProviderType() == null ? StorageConfigEntity.PROVIDER_TELEGRAM : config.getProviderType();
        if (StorageConfigEntity.PROVIDER_TELEGRAM.equals(providerType)) {
            if (config.getWorkerBaseUrl() == null || config.getWorkerBaseUrl().isBlank()) {
                throw new BusinessException("STORAGE019", "该配置未填写 Worker 地址");
            }
            String base = config.getWorkerBaseUrl().trim();
            url = stripTrailingSlash(base) + "/p/" + file.getPublicId() + "/" + file.getContentVersion();
        } else if (ProviderSupport.isPermanentUrlFamily(providerType)) {
            url = publicObjectUrl(providerType, config, locatorKey(file));
        } else if (StorageConfigEntity.PROVIDER_CUSTOM_HTTP.equals(providerType)) {
            // 图床托管直链即永久链接（仅 PUBLIC 可见性可达这里，见上方可见性门禁）
            url = customHttpUrl(file);
        } else {
            throw new BusinessException("STORAGE019", providerType);
        }
        auditService.record("URL_PERMANENT_ISSUE", "USER", userId, "FILE", publicId, null, "OK");
        return new StorageDtos.PermanentUrlView(url);
    }

    // ==================== 可见性与删除 ====================

    @Transactional(rollbackFor = Exception.class)
    public StorageFileEntity changeVisibility(String publicId, String userId, String visibility, boolean adminExempt) {
        fileMapper.lockUploadKey("storage-file:" + publicId);
        StorageFileEntity file = getByPublicId(publicId);
        if (!StorageFileEntity.STATUS_AVAILABLE.equals(file.getStatus())) {
            throw new BusinessException("STORAGE016");
        }
        boolean uploader = userId != null && userId.equals(file.getUploaderId());
        if (!uploader && !adminExempt) {
            folderService.requirePermission(userId, file.getFolderId(), "UPDATE");
        }
        if (!StorageFileEntity.VISIBILITY_PRIVATE.equals(visibility)
                && !StorageFileEntity.VISIBILITY_PUBLIC.equals(visibility)) {
            throw new BusinessException("COMMON002", "非法的可见性值");
        }
        if (visibility.equals(file.getVisibility())) {
            return file;
        }
        Long currentVersion = file.getContentVersion();
        if (currentVersion == null || currentVersion < 1 || currentVersion == Long.MAX_VALUE) {
            throw BusinessException.of("文件内容版本无效或已达到上限，不能修改可见性");
        }
        long oldVersion = currentVersion;
        long nextVersion = oldVersion + 1;
        LocalDateTime updateTime = LocalDateTime.now();
        int changed = fileMapper.update(
                null,
                new LambdaUpdateWrapper<StorageFileEntity>()
                        .eq(StorageFileEntity::getId, file.getId())
                        .eq(StorageFileEntity::getStatus, StorageFileEntity.STATUS_AVAILABLE)
                        .eq(StorageFileEntity::getVisibility, file.getVisibility())
                        .eq(StorageFileEntity::getContentVersion, oldVersion)
                        .set(StorageFileEntity::getVisibility, visibility)
                        .set(StorageFileEntity::getContentVersion, nextVersion)
                        .set(StorageFileEntity::getUpdateTime, updateTime));
        if (changed != 1) {
            throw BusinessException.of("文件状态已变化，请刷新后重试");
        }
        // 仅成功的白名单 CAS 更新才能发布新快照、撤销旧缓存并记录成功。
        file.setVisibility(visibility);
        file.setContentVersion(nextVersion);
        file.setUpdateTime(updateTime);
        // 旧版本缓存键不再对应任何合法可见性（PUBLIC↔PRIVATE 都可能回退），主动失效立即撤销；
        // 必须清「旧版本」键——新版本键还没有任何 URL 指向它
        purgeWorkerCacheQuietly(file, oldVersion);
        auditService.record("FILE_VISIBILITY", "USER", userId, "FILE", publicId, visibility, "OK");
        return file;
    }

    /**
     * 删除：立即删除数据库行并生效，远端清理异步尽力而为——失败仅后端留痕（任务表/审计/日志），不向用户回传。
     * <p>TELEGRAM：远端消息仍走任务表由 Worker 拉取执行 deleteMessage（任务 payload 自带 locator，
     * 与文件行解耦，Worker ack 时文件行已不存在，任务独立归档）；
     * 对象存储系：事务提交后由远端删除线程池调 Provider DELETE API，失败记审计与日志；
     * CUSTOM_HTTP：上游图床无远端删除接口，仅删库行。</p>
     */
    @Transactional(rollbackFor = Exception.class)
    public void requestDelete(String publicId, String userId, boolean adminExempt) {
        fileMapper.lockUploadKey("storage-file:" + publicId);
        StorageFileEntity file = getByPublicId(publicId);
        if (StorageFileEntity.STATUS_DELETED.equals(file.getStatus())) {
            throw new BusinessException("STORAGE021");
        }
        boolean uploader = userId != null && userId.equals(file.getUploaderId());
        if (!uploader && !adminExempt) {
            folderService.requirePermission(userId, file.getFolderId(), "DELETE");
        }
        String providerType = providerTypeOf(file);
        if (StorageConfigEntity.PROVIDER_TELEGRAM.equals(providerType)) {
            // 远端消息删除仍由 Worker 异步执行；任务 payload 自带 locator，文件行删除后仍可完成清理
            StorageTaskEntity task = new StorageTaskEntity();
            task.setTaskType(StorageTaskEntity.TYPE_DELETE_REMOTE);
            task.setFileId(file.getId());
            task.setPayloadJson(file.getProviderLocatorJson() == null ? "{}" : file.getProviderLocatorJson());
            task.setRetryCount(0);
            task.setStatus(StorageTaskEntity.STATUS_PENDING);
            taskMapper.insert(task);
            // 边缘缓存立即可失效：不等 Worker ack，删除后旧 URL 出图窗口 = URL TTL
            purgeWorkerCacheQuietly(file);
            deleteRowOrConflict(file);
            auditService.record(
                    "FILE_DELETE",
                    "USER",
                    userId,
                    "FILE",
                    publicId,
                    "provider=" + providerType + ",task=" + task.getId(),
                    "OK");
            return;
        }
        // 对象存储系：先快照远端定位（行删除后 locator 不可再读），提交后异步清理远端对象
        if (ProviderSupport.isServerManagedFamily(providerType)) {
            StorageConfigEntity config = configCache.getById(file.getStorageConfigId());
            String key = safeLocatorKey(file);
            deleteRowOrConflict(file);
            auditService.record("FILE_DELETE", "USER", userId, "FILE", publicId, "provider=" + providerType, "OK");
            afterCommit(() -> remoteDeleteService.deleteQuietly(publicId, providerType, config, key, userId));
            return;
        }
        // CUSTOM_HTTP 等无远端删除能力的渠道：仅删库行
        deleteRowOrConflict(file);
        auditService.record("FILE_DELETE", "USER", userId, "FILE", publicId, "provider=" + providerType, "OK");
    }

    /** 删除行并按影响行数判定并发冲突，避免两个并发删除都记成功、远端被重复清理。 */
    private void deleteRowOrConflict(StorageFileEntity file) {
        int deleted = fileMapper.deleteById(file.getId());
        if (deleted != 1) {
            throw new BusinessException("STORAGE021");
        }
    }

    /** 事务提交后调度远端清理（回滚时不清理，避免远端已删而库行还在）；无事务上下文（单测/工具）时直接调度 */
    private void afterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }

    /** locator 损坏不阻塞删除：返回 null，远端清理在异步侧记失败留痕 */
    private String safeLocatorKey(StorageFileEntity file) {
        try {
            return locatorKey(file);
        } catch (BusinessException e) {
            return null;
        }
    }

    // ==================== Worker 删除任务协同 ====================

    /**
     * 删除任务租约时长（分钟）：任务被拉取置 RUNNING 后，超过该时长仍未 ack，
     * 视为 Worker 拉取后崩溃/超时，按一次失败回收（走与 ack 失败相同的退避重试 / DEAD 判定）。
     * Worker 单次 cron 远小于该值，正常执行不会被误回收。
     */
    private static final long DELETE_TASK_LEASE_MINUTES = 10;

    /** 拉取待执行的远端删除任务并标记 RUNNING（Worker 定时拉取） */
    @Transactional(rollbackFor = Exception.class)
    public List<StorageDtos.WorkerTaskView> pullDeleteTasks(int limit) {
        LocalDateTime now = LocalDateTime.now();
        // 1. 回收租约过期的 RUNNING 任务：原实现拉取即置 RUNNING 且无任何回收路径，
        //    Worker 拉取后崩溃不 ack，任务会永久卡在 RUNNING、文件永远停留 DELETING。
        //    这里把过期租约当作一次失败处理，复用 ack 失败的指数退避与 MAX_DELETE_RETRY→DEAD 逻辑，
        //    避免「每次崩溃都无限重来」。
        List<StorageTaskEntity> stale = taskMapper.selectList(new LambdaQueryWrapper<StorageTaskEntity>()
                .eq(StorageTaskEntity::getTaskType, StorageTaskEntity.TYPE_DELETE_REMOTE)
                .eq(StorageTaskEntity::getStatus, StorageTaskEntity.STATUS_RUNNING)
                .lt(StorageTaskEntity::getUpdateTime, now.minusMinutes(DELETE_TASK_LEASE_MINUTES))
                .last("LIMIT 100"));
        for (StorageTaskEntity task : stale) {
            log.warn("[Storage] 删除任务租约过期回收: taskId={}, runningSince={}", task.getId(), task.getUpdateTime());
            ackDeleteTask(
                    task.getId(),
                    false,
                    "lease expired: worker did not ack within " + DELETE_TASK_LEASE_MINUTES + " minutes");
        }

        // 2. 拉取可执行的 PENDING 任务
        List<StorageTaskEntity> tasks = taskMapper.selectList(new LambdaQueryWrapper<StorageTaskEntity>()
                .eq(StorageTaskEntity::getTaskType, StorageTaskEntity.TYPE_DELETE_REMOTE)
                .eq(StorageTaskEntity::getStatus, StorageTaskEntity.STATUS_PENDING)
                .and(w ->
                        w.isNull(StorageTaskEntity::getNextRetryTime).or().le(StorageTaskEntity::getNextRetryTime, now))
                .last("LIMIT " + Math.max(1, Math.min(limit, 50))));

        // 3. 条件认领（CAS）：只有仍为 PENDING 的行才能被置 RUNNING，
        //    并发拉取（多个 cron 实例重叠）时同一任务不会被两边同时领走。
        List<StorageDtos.WorkerTaskView> claimed = new java.util.ArrayList<>();
        for (StorageTaskEntity task : tasks) {
            int rows = taskMapper.update(
                    null,
                    new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<StorageTaskEntity>()
                            .eq(StorageTaskEntity::getId, task.getId())
                            .eq(StorageTaskEntity::getStatus, StorageTaskEntity.STATUS_PENDING)
                            .set(StorageTaskEntity::getStatus, StorageTaskEntity.STATUS_RUNNING)
                            .set(StorageTaskEntity::getUpdateTime, now));
            if (rows == 1) {
                task.setStatus(StorageTaskEntity.STATUS_RUNNING);
                task.setUpdateTime(now);
                claimed.add(toTaskView(task));
            }
        }
        return claimed;
    }

    /** Worker 删除确认：成功归档；失败按指数退避重试，超过上限转 DEAD */
    @Transactional(rollbackFor = Exception.class)
    public void ackDeleteTask(long taskId, boolean success, String errorMessage) {
        StorageTaskEntity task = taskMapper.selectById(taskId);
        if (task == null || StorageTaskEntity.STATUS_SUCCESS.equals(task.getStatus())) {
            return;
        }
        LocalDateTime now = LocalDateTime.now();
        task.setUpdateTime(now);
        if (success) {
            task.setStatus(StorageTaskEntity.STATUS_SUCCESS);
            taskMapper.updateById(task);
            ticketService.cleanupAcknowledged(task.getPayloadJson(), true);
            if (task.getFileId() != null) {
                StorageFileEntity file = fileMapper.selectById(task.getFileId());
                if (file != null) {
                    file.setStatus(StorageFileEntity.STATUS_DELETED);
                    file.setDeletedTime(now);
                    file.setUpdateTime(now);
                    fileMapper.updateById(file);
                    // 兜底再清一次边缘缓存（requestDelete 已清过；覆盖上次 purge 失败的情况）
                    purgeWorkerCacheQuietly(file);
                }
            }
            auditService.record(
                    "FILE_DELETE_ACK",
                    "WORKER",
                    String.valueOf(taskId),
                    "FILE",
                    task.getFileId() == null ? null : String.valueOf(task.getFileId()),
                    null,
                    "OK");
            return;
        }
        int retry = (task.getRetryCount() == null ? 0 : task.getRetryCount()) + 1;
        task.setRetryCount(retry);
        task.setErrorMessage(
                errorMessage == null ? "unknown" : errorMessage.substring(0, Math.min(errorMessage.length(), 500)));
        if (retry >= MAX_DELETE_RETRY) {
            task.setStatus(StorageTaskEntity.STATUS_DEAD);
            taskMapper.updateById(task);
            ticketService.cleanupAcknowledged(task.getPayloadJson(), false);
            if (task.getFileId() != null) {
                StorageFileEntity file = fileMapper.selectById(task.getFileId());
                if (file != null) {
                    // 远端消息可能仍存在，保留 locator 供管理员人工处置
                    file.setStatus(StorageFileEntity.STATUS_DELETE_FAILED);
                    file.setUpdateTime(now);
                    fileMapper.updateById(file);
                }
            }
            auditService.record(
                    "FILE_DELETE_DEAD",
                    "WORKER",
                    String.valueOf(taskId),
                    "FILE",
                    null,
                    task.getErrorMessage(),
                    "ERROR");
            return;
        }
        // 指数退避：2^n 分钟
        task.setStatus(StorageTaskEntity.STATUS_PENDING);
        task.setNextRetryTime(now.plusMinutes((long) Math.pow(2, retry)));
        taskMapper.updateById(task);
    }

    /** 从 locator JSON 取字段（缺失返回 null） */
    private String locatorField(StorageFileEntity file, String field) {
        try {
            JsonNode locator = objectMapper.readTree(file.getProviderLocatorJson());
            return locator.path(field).asText(null);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 主动失效 Worker 边缘缓存（TELEGRAM 专用，尽力而为）。
     * <p>删除/停用配置不递增 contentVersion，旧签名 URL 在有效期内仍可从边缘缓存出图；
     * 这里异步逐 Worker 发 purge 请求，把撤销延迟从边缘缓存 TTL 收敛到秒级。
     * 必须异步：purge 是跨网络尽力而为操作，不能拖住删除主流程/事务。</p>
     *
     * @param targetVersion 要清除的缓存键版本号：删除场景传当前版本；
     *                      可见性变更场景必须传「递增前的旧版本」（新版本键还没有 URL 指向）
     */
    private void purgeWorkerCacheQuietly(StorageFileEntity file, long targetVersion) {
        if (file == null || file.getPublicId() == null) {
            return;
        }
        try {
            StorageConfigEntity config = configCache.getById(file.getStorageConfigId());
            workerCachePurgeService.purgeFileAsync(
                    config, file.getPublicId(), targetVersion, locatorField(file, "fileId"));
        } catch (Exception e) {
            log.warn("[Storage] Worker 缓存失效触发异常: publicId={}, {}", file.getPublicId(), e.getMessage());
        }
    }

    /** 以文件当前 contentVersion 为目标版本的便捷重载 */
    private void purgeWorkerCacheQuietly(StorageFileEntity file) {
        if (file == null || file.getContentVersion() == null) {
            return;
        }
        purgeWorkerCacheQuietly(file, file.getContentVersion());
    }

    private String providerTypeOf(StorageFileEntity file) {
        return file.getProviderType() == null ? StorageConfigEntity.PROVIDER_TELEGRAM : file.getProviderType();
    }

    /** 按 Provider HEAD 对象（回执登记校验用）：返回 Content-Length / x-upyun-file-size，缺失 -1 */
    private long headObjectByProvider(String providerType, StorageConfigEntity config, String key) {
        if (ProviderSupport.isS3Family(providerType)) {
            return s3ObjectService.headObject(config, key);
        }
        if (StorageConfigEntity.PROVIDER_COS.equals(providerType)) {
            return cosApiService.headObject(config, key);
        }
        if (StorageConfigEntity.PROVIDER_OSS.equals(providerType)) {
            return ossApiService.headObject(config, key);
        }
        if (StorageConfigEntity.PROVIDER_UPYUN.equals(providerType)) {
            return upyunApiService.headObject(config, key);
        }
        return -1;
    }

    /** 又拍云下载 URL（CDN token 防盗链；tokenKey 未配置时为裸公开 URL） */
    private StorageDtos.DownloadUrlView upyunDownloadUrl(StorageConfigEntity config, String key) {
        UpyunApiService.DownloadUrl url =
                upyunApiService.downloadUrl(config, key, properties.getDownloadUrlTtlSeconds());
        return new StorageDtos.DownloadUrlView(url.url(), url.expiresAtEpochSeconds());
    }

    /** 对象存储系公开 URL：publicBaseUrl + 编码后的对象键（永久链接用） */
    private String publicObjectUrl(String providerType, StorageConfigEntity config, String key) {
        String publicBaseUrl = null;
        try {
            if (ProviderSupport.isS3Family(providerType)) {
                publicBaseUrl = s3ObjectService.optionsOf(config).publicBaseUrl();
            } else if (StorageConfigEntity.PROVIDER_COS.equals(providerType)) {
                publicBaseUrl = cosApiService.optionsOf(config).publicBaseUrl();
            } else if (StorageConfigEntity.PROVIDER_OSS.equals(providerType)) {
                publicBaseUrl = ossApiService.optionsOf(config).publicBaseUrl();
            } else if (StorageConfigEntity.PROVIDER_UPYUN.equals(providerType)) {
                publicBaseUrl = upyunApiService.optionsOf(config).publicBaseUrl();
            }
        } catch (Exception ignored) {
            // options 解析失败走统一报错
        }
        if (publicBaseUrl == null || publicBaseUrl.isBlank()) {
            throw new BusinessException("STORAGE019", "该配置未设置公开访问域名 publicBaseUrl");
        }
        return stripTrailingSlash(publicBaseUrl) + "/" + S3ObjectService.encodeKeyPath(key);
    }

    /** 从 locator JSON 取对象键（R2/S3），缺失视为记录损坏 */
    private String locatorKey(StorageFileEntity file) {
        try {
            JsonNode locator = objectMapper.readTree(file.getProviderLocatorJson());
            String key = locator.path("key").asText(null);
            if (key == null || key.isBlank()) {
                throw new BusinessException("STORAGE016");
            }
            return key;
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException("STORAGE016");
        }
    }

    /** CUSTOM_HTTP locator：上游图床托管的直链 URL（上传时经响应映射存入），缺失视为记录损坏 */
    private String customHttpUrl(StorageFileEntity file) {
        try {
            JsonNode locator = objectMapper.readTree(file.getProviderLocatorJson());
            String url = locator.path("url").asText(null);
            if (url == null || url.isBlank()) {
                throw new BusinessException("STORAGE016");
            }
            return url;
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException("STORAGE016");
        }
    }

    /** 对象存储系 locator：记录桶/端点（TELEGRAM 之外的家族通用） */
    private String buildObjectLocator(
            String providerType, StorageConfigEntity config, String objectKey, String publicId) {
        ObjectNode node = objectMapper.createObjectNode();
        try {
            if (ProviderSupport.isS3Family(providerType)) {
                S3ObjectService.S3Options options = s3ObjectService.optionsOf(config);
                node.put("bucket", options.bucket());
                node.put("endpoint", options.endpoint());
            } else if (StorageConfigEntity.PROVIDER_COS.equals(providerType)) {
                CosApiService.CosOptions options = cosApiService.optionsOf(config);
                node.put("bucket", options.bucket());
                node.put("region", options.region());
            } else if (StorageConfigEntity.PROVIDER_OSS.equals(providerType)) {
                OssApiService.OssOptions options = ossApiService.optionsOf(config);
                node.put("bucket", options.bucket());
                node.put("endpoint", options.endpoint());
            } else if (StorageConfigEntity.PROVIDER_UPYUN.equals(providerType)) {
                UpyunApiService.UpyunOptions options = upyunApiService.optionsOf(config);
                node.put("bucket", options.bucket());
                node.put("endpoint", options.endpoint());
            }
        } catch (Exception e) {
            node.put("bucket", "unknown");
        }
        node.put("key", objectKey);
        node.put("publicId", publicId);
        return node.toString();
    }

    private String stripTrailingSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    private StorageDtos.WorkerTaskView toTaskView(StorageTaskEntity task) {
        try {
            JsonNode locator = objectMapper.readTree(task.getPayloadJson());
            return new StorageDtos.WorkerTaskView(
                    task.getId(),
                    locator.path("chatId").asText(null),
                    locator.path("messageId").asText(null),
                    locator.path("publicId").asText(null));
        } catch (Exception e) {
            log.warn("[Storage] 删除任务 payload 解析失败: taskId={}", task.getId());
            return new StorageDtos.WorkerTaskView(task.getId(), null, null, null);
        }
    }

    private String buildLocator(String chatId, StorageDtos.WorkerCallbackReq req, String publicId) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("chatId", chatId);
        node.put("messageId", req.messageId());
        node.put("fileId", req.telegramFileId());
        node.put("fileUniqueId", req.fileUniqueId());
        node.put("publicId", publicId);
        return node.toString();
    }

    private String sanitizeName(String name) {
        if (name == null) {
            return "";
        }
        String cleaned = name.replaceAll("[\\p{Cntrl}/\\\\]", "_").trim();
        return cleaned.length() > 255 ? cleaned.substring(cleaned.length() - 255) : cleaned;
    }

    /** 回执登记只能落在仍存在且启用的目录：票据有效期内目录可能被删除/停用。 */
    private StorageFolderEntity requireEnabledFolder(Long folderId) {
        StorageFolderEntity folder = folderService.getById(folderId);
        if (folder == null) {
            throw new BusinessException("STORAGE016");
        }
        if (!StorageFolderEntity.STATUS_ENABLED.equals(folder.getStatus())) {
            throw new BusinessException("STORAGE025");
        }
        return folder;
    }

    private String normalizeMime(String mime) {
        String m = mime == null ? "application/octet-stream" : mime.trim().toLowerCase();
        int semicolon = m.indexOf(';');
        if (semicolon > 0) {
            m = m.substring(0, semicolon).trim();
        }
        // 文件 MIME 会进入下载响应头/上游 multipart Content-Type：仅接受 RFC 9110 token/token，
        // 拒绝 CR/LF/引号等可构造响应头或表单头注入的字符。
        if (m.isEmpty() || m.length() > 255 || !m.matches("[!#$%&'*+.^_`|~0-9a-z-]+/[!#$%&'*+.^_`|~0-9a-z-]+")) {
            throw new BusinessException("COMMON002", "非法的 MIME 类型");
        }
        return m;
    }

    @Transactional(rollbackFor = Exception.class)
    public StorageFileEntity changeVisibility(String publicId, String userId, String visibility) {
        return changeVisibility(publicId, userId, visibility, false);
    }

    @Transactional(rollbackFor = Exception.class)
    public void requestDelete(String publicId, String userId) {
        requestDelete(publicId, userId, false);
    }
}
