package com.astral.storage.service;

import com.astral.common.exception.BusinessException;
import com.astral.job.api.JobArtifactStorage;
import com.astral.storage.entity.StorageConfigEntity;
import com.astral.storage.entity.StorageFileEntity;
import com.astral.storage.entity.StorageFolderEntity;
import com.astral.storage.mapper.StorageFileMapper;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** Service-principal private storage; generic user tickets and asynchronous requestDelete are deliberately not used. */
@Service
public final class JobArtifactStorageBridge implements JobArtifactStorage {
    public static final String UPLOADER_TYPE = "JOB_SERVICE";
    private static final int MAX_BYTES = 8 * 1024 * 1024;
    private static final DateTimeFormatter DATE =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
    private static final TypeReference<Map<String, Object>> OBJECT = new TypeReference<>() {};
    private final JdbcTemplate jdbc;
    private final StorageFileMapper files;
    private final S3ObjectService s3;
    private final JsonMapper json;
    private final long configId;
    private final long folderId;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    public JobArtifactStorageBridge(
            JdbcTemplate jdbc,
            StorageFileMapper files,
            S3ObjectService s3,
            JsonMapper json,
            @Value("${astral.job.artifacts.storage-config-id:0}") long configId,
            @Value("${astral.job.artifacts.private-folder-id:0}") long folderId) {
        this.jdbc = jdbc;
        this.files = files;
        this.s3 = s3;
        this.json = json;
        this.configId = configId;
        this.folderId = folderId;
    }

    @Override
    public Upload begin(UploadRequest request) {
        requireTransaction();
        files.lockUploadKey("storage-folder-tree");
        validatePrincipal(request.principal());
        StorageFolderEntity folder = privateFolder(true);
        StorageConfigEntity config = config(configId, true);
        if (request.sizeBytes() > MAX_BYTES
                || config.getMaxFileSize() != null && request.sizeBytes() > config.getMaxFileSize())
            throw unavailable();
        String uploadRef =
                "job-artifact:" + sha(request.principal().artifactKey().getBytes(StandardCharsets.UTF_8));
        List<StorageFileEntity> prior = jdbc.query(
                "SELECT * FROM sys_storage_file WHERE upload_id=? FOR UPDATE",
                BeanPropertyRowMapper.newInstance(StorageFileEntity.class),
                uploadRef);
        if (!prior.isEmpty()) {
            StorageFileEntity file = prior.getFirst();
            requireServiceFile(file, request.principal());
            return new Upload(uploadRef, locator(file));
        }
        String publicId = UUID.randomUUID().toString();
        String key = "private/job/" + request.principal().ownerNamespace() + "/"
                + request.principal().executionId() + "/" + UUID.randomUUID();
        S3ObjectService.S3Options options = s3.optionsOf(config);
        Locator locator = new Locator(
                config.getProviderType(),
                config.getId(),
                config.getConfigVersion(),
                options.bucket(),
                key,
                null,
                publicId,
                fingerprint(config));
        StorageFileEntity file = new StorageFileEntity();
        file.setPublicId(publicId);
        file.setUploadId(uploadRef);
        file.setFolderId(folder.getId());
        file.setStorageConfigId(config.getId());
        file.setProviderType(config.getProviderType());
        file.setProviderLocatorJson(
                json.writeValueAsString(Map.of("artifact", request.principal(), "locator", locator)));
        file.setOriginalName("artifact");
        file.setContentType(request.mime());
        file.setSizeBytes(request.sizeBytes());
        file.setChecksum(request.sha256());
        file.setContentVersion(1L);
        file.setVisibility("PRIVATE");
        file.setStatus("ORPHAN_POSSIBLE");
        file.setUploaderType(UPLOADER_TYPE);
        file.setUploaderId(request.principal().ownerNamespace());
        files.insert(file);
        return new Upload(uploadRef, locator);
    }

    @Override
    public void put(UploadRequest request, Upload upload, byte[] content) {
        requireNoTransaction();
        if (content == null
                || content.length != request.sizeBytes()
                || !sha(content).equals(request.sha256()))
            throw new IllegalArgumentException("Artifact upload content changed");
        StorageConfigEntity config = boundConfig(upload.locator());
        requireRegistration(request.principal(), upload.locator(), false);
        long deadline = deadline();
        HttpResponse<byte[]> response = send("PUT", config, upload.locator(), content, null, true, deadline);
        // Conditional create makes a retry idempotent, including in a versioned bucket. Verification still checks exact
        // content.
        if (response.statusCode() != 412 && response.statusCode() / 100 != 2) throw unavailable();
    }

    @Override
    public Optional<Verified> verify(UploadRequest request, Upload upload) {
        requireNoTransaction();
        StorageConfigEntity config = boundConfig(upload.locator());
        requireRegistration(request.principal(), upload.locator(), false);
        long deadline = deadline();
        HttpResponse<byte[]> response =
                send("GET", config, upload.locator(), null, upload.locator().objectVersion(), false, deadline);
        if (response.statusCode() == 404) return Optional.empty();
        if (response.statusCode() != 200) throw unavailable();
        if (response.body().length != request.sizeBytes()
                || !sha(response.body()).equals(request.sha256()))
            throw new IllegalStateException("Private artifact integrity mismatch");
        assertPrivate(config, upload.locator(), deadline);
        String version = response.headers()
                .firstValue("x-amz-version-id")
                .orElse(upload.locator().objectVersion());
        Locator exact = version(upload.locator(), version);
        return Optional.of(new Verified(exact, request.sizeBytes(), request.sha256()));
    }

    @Override
    public void completeUpload(Principal principal, Verified verified) {
        requireTransaction();
        files.lockUploadKey("storage-folder-tree");
        privateFolder(true);
        Locator exact = verified.locator();
        config(exact.configId(), true);
        boundConfig(exact);
        validatePrincipal(principal);
        List<StorageFileEntity> rows = jdbc.query(
                "SELECT * FROM sys_storage_file WHERE public_id=? FOR UPDATE",
                BeanPropertyRowMapper.newInstance(StorageFileEntity.class),
                exact.storagePublicId());
        if (rows.size() != 1) throw unavailable();
        StorageFileEntity file = rows.getFirst();
        requireServiceFile(file, principal);
        Locator stored = locator(file);
        validateStoredLocator(principal, stored);
        if (!version(exact, stored.objectVersion()).equals(stored)
                || stored.objectVersion() != null && !stored.objectVersion().equals(exact.objectVersion())
                || file.getSizeBytes() == null
                || file.getSizeBytes() != verified.sizeBytes()
                || !verified.sha256().equals(file.getChecksum())) throw unavailable();
        Integer pending = jdbc.queryForObject(
                "SELECT COUNT(*) FROM job_artifact WHERE artifact_key=? AND execution_id=? AND attempt_id=? AND owner_namespace=? AND state='UPLOADING'",
                Integer.class,
                principal.artifactKey(),
                principal.executionId(),
                principal.attemptId(),
                principal.ownerNamespace());
        if (pending == null || pending != 1) throw unavailable();
        int updated = jdbc.update(
                "UPDATE sys_storage_file SET provider_locator_json=?,status='AVAILABLE',update_time=CURRENT_TIMESTAMP WHERE public_id=? AND uploader_type=? AND status IN ('ORPHAN_POSSIBLE','AVAILABLE')",
                json.writeValueAsString(Map.of("artifact", principal, "locator", exact)),
                exact.storagePublicId(),
                UPLOADER_TYPE);
        if (updated != 1) throw unavailable();
    }

    @Override
    public PrivateRead read(Principal principal, Locator locator, Duration maxLifetime) {
        requireNoTransaction();
        if (maxLifetime.isNegative() || maxLifetime.isZero() || maxLifetime.compareTo(Duration.ofSeconds(60)) > 0)
            throw new IllegalArgumentException("Private URL lifetime must be at most sixty seconds");
        StorageConfigEntity config = boundConfig(locator);
        StorageFileEntity file = requireRegistration(principal, locator, false);
        if (!"AVAILABLE".equals(file.getStatus())) throw new BusinessException("ARTIFACT_NOT_AVAILABLE");
        long deadline = deadline();
        HttpResponse<byte[]> head = send("HEAD", config, locator, null, locator.objectVersion(), false, deadline);
        if (head.statusCode() != 200) throw unavailable();
        assertPrivate(config, locator, deadline);
        Instant issued = Instant.now();
        long seconds = Math.max(1, Math.min(60, maxLifetime.toSeconds()));
        return new PrivateRead(
                presigned("GET", config, locator, locator.objectVersion(), seconds, issued),
                issued.plusSeconds(seconds));
    }

    @Override
    public void beginDeletion(Principal principal, Locator locator) {
        requireTransaction();
        files.lockUploadKey("storage-folder-tree");
        validatePrincipal(principal);
        validateStoredLocator(principal, locator);
        List<StorageFileEntity> rows = jdbc.query(
                "SELECT * FROM sys_storage_file WHERE public_id=? FOR UPDATE",
                BeanPropertyRowMapper.newInstance(StorageFileEntity.class),
                locator.storagePublicId());
        if (rows.isEmpty()) return;
        requireServiceFile(rows.getFirst(), principal);
        jdbc.update(
                "UPDATE sys_storage_file SET status='DELETING',update_time=CURRENT_TIMESTAMP WHERE public_id=? AND uploader_type=? AND status<>'DELETED'",
                locator.storagePublicId(),
                UPLOADER_TYPE);
    }

    @Override
    public DeleteStatus delete(Principal principal, Locator locator) {
        requireNoTransaction();
        validatePrincipal(principal);
        validateStoredLocator(principal, locator);
        StorageConfigEntity config = boundConfig(locator);
        List<StorageFileEntity> registration = jdbc.query(
                "SELECT * FROM sys_storage_file WHERE public_id=?",
                BeanPropertyRowMapper.newInstance(StorageFileEntity.class),
                locator.storagePublicId());
        if (!registration.isEmpty()) {
            StorageFileEntity file = registration.getFirst();
            requireServiceFile(file, principal);
            if (!"DELETING".equals(file.getStatus()) && !"DELETED".equals(file.getStatus())) throw unavailable();
        }
        Integer references = jdbc.queryForObject(
                "SELECT COUNT(*) FROM sys_storage_file WHERE public_id<>? AND status<>'DELETED' AND storage_config_id=? AND (provider_locator_json::jsonb->'locator'->>'objectKey'=? OR provider_locator_json::jsonb->>'key'=?)",
                Integer.class,
                locator.storagePublicId(),
                locator.configId(),
                locator.objectKey(),
                locator.objectKey());
        if (references != null && references > 0) return DeleteStatus.RETAINED_REFERENCE;
        long deadline = deadline();
        String exactVersion = locator.objectVersion();
        HttpResponse<byte[]> head = send("HEAD", config, locator, null, exactVersion, false, deadline);
        if (head.statusCode() == 404) return DeleteStatus.CONFIRMED_ABSENT;
        if (head.statusCode() != 200) throw unavailable();
        if (exactVersion == null) {
            // Orphan upload recovery discovers and verifies the exact version before deleting it.
            HttpResponse<byte[]> object = send("GET", config, locator, null, null, false, deadline);
            if (object.statusCode() == 404) return DeleteStatus.CONFIRMED_ABSENT;
            if (object.statusCode() != 200) throw unavailable();
            List<String> hashes = jdbc.queryForList(
                    "SELECT sha256 FROM job_artifact WHERE artifact_key=? AND execution_id=? AND attempt_id=? AND owner_namespace=? AND state='DELETING'",
                    String.class,
                    principal.artifactKey(),
                    principal.executionId(),
                    principal.attemptId(),
                    principal.ownerNamespace());
            if (hashes.size() != 1 || !hashes.getFirst().equals(sha(object.body()))) throw unavailable();
            exactVersion = object.headers().firstValue("x-amz-version-id").orElse(null);
        }
        HttpResponse<byte[]> deleted = send("DELETE", config, locator, null, exactVersion, false, deadline);
        if (deleted.statusCode() / 100 != 2 && deleted.statusCode() != 404) return DeleteStatus.RETRYABLE_FAILURE;
        HttpResponse<byte[]> absent = send("HEAD", config, locator, null, exactVersion, false, deadline);
        if (absent.statusCode() == 404) return DeleteStatus.CONFIRMED_ABSENT;
        if (absent.statusCode() == 200) return DeleteStatus.RETRYABLE_FAILURE;
        throw unavailable();
    }

    @Override
    public void completeDeletion(Principal principal, Locator locator) {
        requireTransaction();
        validatePrincipal(principal);
        List<StorageFileEntity> rows = jdbc.query(
                "SELECT * FROM sys_storage_file WHERE public_id=? FOR UPDATE",
                BeanPropertyRowMapper.newInstance(StorageFileEntity.class),
                locator.storagePublicId());
        if (rows.isEmpty()) return;
        requireServiceFile(rows.getFirst(), principal);
        jdbc.update(
                "UPDATE sys_storage_file SET status='DELETED',deleted_time=CURRENT_TIMESTAMP,update_time=CURRENT_TIMESTAMP WHERE public_id=? AND uploader_type=?",
                locator.storagePublicId(),
                UPLOADER_TYPE);
    }

    private StorageFolderEntity privateFolder(boolean lock) {
        if (folderId < 1) throw unavailable();
        List<StorageFolderEntity> rows = jdbc.query(
                lock
                        ? "SELECT * FROM sys_storage_folder WHERE id=? FOR UPDATE"
                        : "SELECT * FROM sys_storage_folder WHERE id=?",
                BeanPropertyRowMapper.newInstance(StorageFolderEntity.class),
                folderId);
        if (rows.size() != 1) throw unavailable();
        StorageFolderEntity folder = rows.getFirst();
        if (!"PRIVATE".equals(folder.getVisibility())
                || !"ENABLED".equals(folder.getStatus())
                || !"PLUGIN".equals(folder.getOwnerType())
                || !"job".equals(folder.getOwnerId())) throw unavailable();
        return folder;
    }

    private StorageConfigEntity config(long id, boolean lock) {
        if (id < 1) throw unavailable();
        List<StorageConfigEntity> rows = jdbc.query(
                lock
                        ? "SELECT * FROM sys_storage_config WHERE id=? FOR SHARE"
                        : "SELECT * FROM sys_storage_config WHERE id=?",
                BeanPropertyRowMapper.newInstance(StorageConfigEntity.class),
                id);
        if (rows.size() != 1) throw unavailable();
        StorageConfigEntity config = rows.getFirst();
        if (!StorageConfigEntity.STATUS_ENABLED.equals(config.getStatus())
                || !ProviderSupport.isS3Family(config.getProviderType())
                || config.getConfigVersion() == null
                || config.getConfigVersion() < 1) throw unavailable();
        S3ObjectService.S3Options options = s3.optionsOf(config);
        if (options.publicBaseUrl() != null && !options.publicBaseUrl().isBlank()) throw unavailable();
        return config;
    }

    private StorageConfigEntity boundConfig(Locator locator) {
        StorageConfigEntity config = config(locator.configId(), false);
        S3ObjectService.S3Options options = s3.optionsOf(config);
        if (config.getConfigVersion() != locator.configVersion()
                || !config.getProviderType().equals(locator.provider())
                || !options.bucket().equals(locator.bucket())
                || !fingerprint(config).equals(locator.configFingerprint())) throw unavailable();
        return config;
    }

    private String fingerprint(StorageConfigEntity config) {
        S3ObjectService.S3Options o = s3.optionsOf(config);
        return sha((config.getProviderType() + "\n" + o.endpoint() + "\n" + o.region() + "\n" + o.bucket())
                .getBytes(StandardCharsets.UTF_8));
    }

    private StorageFileEntity requireRegistration(Principal principal, Locator locator, boolean optional) {
        validatePrincipal(principal);
        validateStoredLocator(principal, locator);
        privateFolder(false);
        List<StorageFileEntity> rows = jdbc.query(
                "SELECT * FROM sys_storage_file WHERE public_id=?",
                BeanPropertyRowMapper.newInstance(StorageFileEntity.class),
                locator.storagePublicId());
        if (rows.isEmpty()) throw unavailable();
        StorageFileEntity file = rows.getFirst();
        requireServiceFile(file, principal);
        Locator stored = locator(file);
        if (!stored.objectKey().equals(locator.objectKey())
                || stored.configId() != locator.configId()
                || !stored.configFingerprint().equals(locator.configFingerprint())) throw unavailable();
        return file;
    }

    private void requireServiceFile(StorageFileEntity file, Principal principal) {
        if (!UPLOADER_TYPE.equals(file.getUploaderType())
                || !"PRIVATE".equals(file.getVisibility())
                || file.getFolderId() != folderId) throw unavailable();
        Map<String, Object> metadata = json.readValue(file.getProviderLocatorJson(), OBJECT);
        Principal stored = json.convertValue(metadata.get("artifact"), Principal.class);
        if (!stored.equals(principal)) throw unavailable();
    }

    private Locator locator(StorageFileEntity file) {
        Map<String, Object> root = json.readValue(file.getProviderLocatorJson(), OBJECT);
        return json.convertValue(root.get("locator"), Locator.class);
    }

    private void validateStoredLocator(Principal principal, Locator locator) {
        List<String> rows = jdbc.queryForList(
                "SELECT locator_json FROM job_artifact WHERE artifact_key=? AND execution_id=? AND attempt_id=? AND owner_namespace=?",
                String.class,
                principal.artifactKey(),
                principal.executionId(),
                principal.attemptId(),
                principal.ownerNamespace());
        if (rows.size() != 1
                || rows.getFirst() == null
                || !json.readValue(rows.getFirst(), Upload.class).locator().equals(locator)) throw unavailable();
    }

    private void validatePrincipal(Principal principal) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM job_artifact a JOIN job_execution e ON e.id=a.execution_id JOIN job_definition d ON d.id=e.definition_id WHERE a.artifact_key=? AND a.execution_id=? AND a.attempt_id=? AND a.owner_namespace=? AND d.owner_namespace=a.owner_namespace",
                Integer.class,
                principal.artifactKey(),
                principal.executionId(),
                principal.attemptId(),
                principal.ownerNamespace());
        if (count == null || count != 1) throw unavailable();
    }

    private void assertPrivate(StorageConfigEntity config, Locator locator, long deadline) {
        S3ObjectService.S3Options o = s3.optionsOf(config);
        String url = o.endpoint() + "/" + o.bucket() + "/" + S3ObjectService.encodeKeyPath(locator.objectKey());
        HttpResponse<byte[]> anonymous = exchange(HttpRequest.newBuilder(URI.create(url))
                .timeout(remaining(deadline))
                .method("HEAD", HttpRequest.BodyPublishers.noBody())
                .build());
        if (!List.of(401, 403, 404).contains(anonymous.statusCode())) throw unavailable();
    }

    private HttpResponse<byte[]> send(
            String method,
            StorageConfigEntity config,
            Locator locator,
            byte[] bytes,
            String version,
            boolean conditional,
            long deadline) {
        String signed = presigned(method, config, locator, version, 30, Instant.now());
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(signed)).timeout(remaining(deadline));
        if (conditional) request.header("If-None-Match", "*");
        request.method(
                method,
                bytes == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(bytes));
        return exchange(request.build());
    }

    private HttpResponse<byte[]> exchange(HttpRequest request) {
        try {
            return http.send(request, info -> new BoundedBody());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw unavailable();
        } catch (java.io.IOException failure) {
            throw unavailable();
        }
    }

    private String presigned(
            String method, StorageConfigEntity config, Locator locator, String version, long ttl, Instant instant) {
        S3ObjectService.S3Options o = s3.optionsOf(config);
        String timestamp = DATE.format(instant),
                day = timestamp.substring(0, 8),
                scope = day + "/" + o.region() + "/s3/aws4_request";
        URI endpoint = URI.create(o.endpoint());
        TreeMap<String, String> query = new TreeMap<>();
        query.put("X-Amz-Algorithm", "AWS4-HMAC-SHA256");
        query.put("X-Amz-Credential", o.accessKeyId() + "/" + scope);
        query.put("X-Amz-Date", timestamp);
        query.put("X-Amz-Expires", Long.toString(ttl));
        query.put("X-Amz-SignedHeaders", "host");
        if (version != null) query.put("versionId", version);
        String canonical = query.entrySet().stream()
                .map(e -> encode(e.getKey()) + "=" + encode(e.getValue()))
                .collect(java.util.stream.Collectors.joining("&"));
        String path = "/" + o.bucket() + "/" + S3ObjectService.encodeKeyPath(locator.objectKey());
        String authority = endpoint.getRawAuthority();
        String request = method + "\n" + path + "\n" + canonical + "\nhost:" + authority + "\n\nhost\nUNSIGNED-PAYLOAD";
        String sign =
                "AWS4-HMAC-SHA256\n" + timestamp + "\n" + scope + "\n" + sha(request.getBytes(StandardCharsets.UTF_8));
        byte[] key = hmac(("AWS4" + o.secretAccessKey()).getBytes(StandardCharsets.UTF_8), day);
        key = hmac(key, o.region());
        key = hmac(key, "s3");
        key = hmac(key, "aws4_request");
        return o.endpoint() + path + "?" + canonical + "&X-Amz-Signature="
                + HexFormat.of().formatHex(hmac(key, sign));
    }

    private static Locator version(Locator l, String version) {
        return new Locator(
                l.provider(),
                l.configId(),
                l.configVersion(),
                l.bucket(),
                l.objectKey(),
                version,
                l.storagePublicId(),
                l.configFingerprint());
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8)
                .replace("+", "%20")
                .replace("%7E", "~");
    }

    private static byte[] hmac(byte[] key, String text) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(text.getBytes(StandardCharsets.UTF_8));
        } catch (java.security.GeneralSecurityException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static String sha(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.GeneralSecurityException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static long deadline() {
        return System.nanoTime() + Duration.ofSeconds(30).toNanos();
    }

    private static Duration remaining(long deadline) {
        long nanos = deadline - System.nanoTime();
        if (nanos <= 0) throw unavailable();
        return Duration.ofNanos(Math.min(nanos, Duration.ofSeconds(10).toNanos()));
    }

    private static BusinessException unavailable() {
        return new BusinessException("ARTIFACT_STORE_UNAVAILABLE");
    }

    private static void requireTransaction() {
        if (!TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Artifact metadata requires its caller transaction");
    }

    private static void requireNoTransaction() {
        if (TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Artifact remote I/O cannot run in a database transaction");
    }

    private static final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> body = new CompletableFuture<>();
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private Flow.Subscription subscription;

        @Override
        public CompletionStage<byte[]> getBody() {
            return body;
        }

        @Override
        public void onSubscribe(Flow.Subscription value) {
            subscription = value;
            value.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(List<ByteBuffer> chunks) {
            for (ByteBuffer chunk : chunks) {
                if (bytes.size() + chunk.remaining() > MAX_BYTES) {
                    subscription.cancel();
                    body.completeExceptionally(new IllegalStateException("Artifact response exceeded size budget"));
                    return;
                }
                byte[] buffer = new byte[chunk.remaining()];
                chunk.get(buffer);
                bytes.writeBytes(buffer);
            }
        }

        @Override
        public void onError(Throwable failure) {
            body.completeExceptionally(failure);
        }

        @Override
        public void onComplete() {
            body.complete(bytes.toByteArray());
        }
    }
}
