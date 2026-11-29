package com.astral.job.api;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * Private artifact storage owned by the host. Locator records contain references, never credentials or permanent URLs.
 * begin/completeUpload/beginDeletion/completeDeletion are local database operations in the caller transaction; every other operation performs at most
 * thirty seconds of synchronous external I/O and must reject an ambient database transaction.
 */
public interface JobArtifactStorage {
    record Principal(String ownerNamespace, long executionId, long attemptId, String artifactKey) {
        public Principal {
            if (ownerNamespace == null
                    || !ownerNamespace.matches("[a-z][a-z0-9_.-]{0,63}")
                    || executionId < 1
                    || attemptId < 1
                    || artifactKey == null
                    || artifactKey.isBlank()
                    || artifactKey.length() > 192) throw new IllegalArgumentException("Invalid artifact principal");
        }
    }

    record UploadRequest(Principal principal, String mime, long sizeBytes, String sha256) {
        public UploadRequest {
            Objects.requireNonNull(principal, "principal");
            if (mime == null
                    || !mime.matches("[a-zA-Z0-9!#$&^_.+-]+/[a-zA-Z0-9!#$&^_.+-]+")
                    || mime.length() > 128
                    || sizeBytes < 0
                    || sha256 == null
                    || !sha256.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("Invalid artifact content metadata");
            }
        }
    }

    /** Immutable remote location; versionId is required for providers that can overwrite/reuse a key. */
    record Locator(
            String provider,
            long configId,
            long configVersion,
            String bucket,
            String objectKey,
            String objectVersion,
            String storagePublicId,
            String configFingerprint) {
        public Locator {
            if (provider == null
                    || provider.isBlank()
                    || provider.length() > 32
                    || configId < 1
                    || configVersion < 1
                    || bucket == null
                    || bucket.isBlank()
                    || bucket.length() > 128
                    || objectKey == null
                    || objectKey.isBlank()
                    || objectKey.length() > 512
                    || objectKey.contains("..")
                    || objectVersion != null && objectVersion.length() > 256
                    || storagePublicId == null
                    || storagePublicId.isBlank()
                    || storagePublicId.length() > 64
                    || configFingerprint == null
                    || !configFingerprint.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("Invalid private artifact locator");
            }
        }
    }

    record Upload(String uploadRef, Locator locator, boolean putConfirmed) {
        public Upload(String uploadRef, Locator locator) {
            this(uploadRef, locator, false);
        }

        public Upload {
            if (uploadRef == null || uploadRef.isBlank() || uploadRef.length() > 128)
                throw new IllegalArgumentException("Invalid upload reference");
            Objects.requireNonNull(locator, "locator");
        }
    }

    record Verified(Locator locator, long sizeBytes, String sha256) {
        public Verified {
            Objects.requireNonNull(locator, "locator");
            if (sizeBytes < 0 || sha256 == null || !sha256.matches("[0-9a-f]{64}"))
                throw new IllegalArgumentException("Invalid verified artifact");
        }
    }

    record PrivateRead(String url, Instant expiresAt) {
        public PrivateRead {
            Objects.requireNonNull(url, "url");
            Objects.requireNonNull(expiresAt, "expiresAt");
        }
    }

    enum DeleteStatus {
        CONFIRMED_ABSENT,
        RETAINED_REFERENCE,
        RETRYABLE_FAILURE
    }

    /** Must validate a dedicated PRIVATE directory, enabled private provider and service-principal ownership. No network I/O. */
    Upload begin(UploadRequest request);

    /** Upload the exact content under a never-reused object key; a repeated upload must not create another registration. */
    void put(UploadRequest request, Upload upload, byte[] content);

    /** Read and hash the exact object, distinguishing a genuine 404 from transport, permission or configuration failures. */
    Optional<Verified> verify(UploadRequest request, Upload upload);

    /** Publish local registration only after the caller fences the artifact capability. No external I/O. */
    default void completeUpload(Principal principal, Verified verified) {}

    /** Returns a private read URL with lifetime no longer than maxLifetime (caller always passes at most sixty seconds). */
    PrivateRead read(Principal principal, Locator locator, Duration maxLifetime);

    /** Mark the local registration for deletion in the caller transaction after claiming the artifact delete epoch. */
    default void beginDeletion(Principal principal, Locator locator) {}

    /** Returns only after deleting the exact object/version and positively confirming its absence. Never deletes local metadata. */
    DeleteStatus delete(Principal principal, Locator locator);

    /** After the owning artifact delete epoch is fenced, remove/unbind this private service registration locally. No network I/O. */
    void completeDeletion(Principal principal, Locator locator);
}
