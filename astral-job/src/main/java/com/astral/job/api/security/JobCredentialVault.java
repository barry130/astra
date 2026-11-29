package com.astral.job.api.security;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;
import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Deployment-keyed authenticated encryption for persisted credentials. */
public final class JobCredentialVault {

    private static final int VERSION = 1;
    private static final int AAD_VERSION = 1;
    private static final int KEY_BYTES = 32;
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BYTES = 16;
    private static final int MAX_KEYS = 64;
    private static final int MAX_PLAINTEXT_BYTES = 1_048_576;
    private static final int MAX_ENVELOPE_CHARS = ((MAX_PLAINTEXT_BYTES + 2) / 3) * 4 + 512;
    private static final byte[] AAD_MAGIC = "astral.job.credentials".getBytes(StandardCharsets.US_ASCII);
    private static final Pattern KEY_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,63}");
    private static final Pattern CONTEXT_TOKEN = Pattern.compile("[a-z][a-z0-9_]{0,63}");
    private static final SecureRandom NONCES = new SecureRandom();
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    private final String activeKeyId;
    private final Map<String, SecretKey> keys;

    /** Each configured key is standard Base64 encoding of exactly 32 bytes. */
    public JobCredentialVault(String activeKeyId, Map<String, String> configuredKeys) {
        if (activeKeyId != null && !validKeyId(activeKeyId)) {
            throw invalidConfiguration();
        }
        if (configuredKeys == null || configuredKeys.size() > MAX_KEYS) {
            throw invalidConfiguration();
        }
        Map<String, SecretKey> loaded = new HashMap<>();
        configuredKeys.forEach((id, value) -> {
            if (!validKeyId(id)) {
                throw invalidConfiguration();
            }
            loaded.put(id, decodeKey(value));
        });
        this.activeKeyId = activeKeyId;
        this.keys = Map.copyOf(loaded);
    }

    public boolean canSeal() {
        return activeKeyId != null && keys.containsKey(activeKeyId);
    }

    public String seal(String namespace, long ownerId, String field, long secretRevision, String plaintext) {
        validateContext(namespace, ownerId, field);
        if (secretRevision < 1
                || plaintext == null
                || plaintext.length() > MAX_PLAINTEXT_BYTES
                || !StandardCharsets.UTF_8.newEncoder().canEncode(plaintext)) {
            throw new IllegalArgumentException("Invalid credential value or revision");
        }
        byte[] clear = plaintext.getBytes(StandardCharsets.UTF_8);
        try {
            if (clear.length > MAX_PLAINTEXT_BYTES) {
                throw new IllegalArgumentException("Credential value exceeds size limit");
            }
            return encrypt(namespace, ownerId, field, secretRevision, clear);
        } finally {
            Arrays.fill(clear, (byte) 0);
        }
    }

    /** The revision is authenticated from the envelope. Other fields' revisions may advance independently. */
    public String open(String namespace, long ownerId, String field, String stored) {
        validateContext(namespace, ownerId, field);
        byte[] clear = decrypt(namespace, ownerId, field, parse(stored));
        try {
            return new String(clear, StandardCharsets.UTF_8);
        } finally {
            Arrays.fill(clear, (byte) 0);
        }
    }

    /** Rewraps with the active key and verifies the result. Callers persist it with a ciphertext or row CAS. */
    public String rotate(String namespace, long ownerId, String field, String stored) {
        validateContext(namespace, ownerId, field);
        requireWriteKey();
        Envelope previous = parse(stored);
        byte[] clear = decrypt(namespace, ownerId, field, previous);
        try {
            if (activeKeyId.equals(previous.keyId())) {
                return stored;
            }
            String rotated = encrypt(namespace, ownerId, field, previous.secretRevision(), clear);
            byte[] verified = decrypt(namespace, ownerId, field, parse(rotated));
            try {
                if (!MessageDigest.isEqual(clear, verified)) {
                    throw failure(Failure.CRYPTO_UNAVAILABLE);
                }
                return rotated;
            } finally {
                Arrays.fill(verified, (byte) 0);
            }
        } finally {
            Arrays.fill(clear, (byte) 0);
        }
    }

    private String encrypt(String namespace, long ownerId, String field, long secretRevision, byte[] clear) {
        SecretKey key = requireWriteKey();
        byte[] nonce = new byte[NONCE_BYTES];
        NONCES.nextBytes(nonce);
        byte[] encrypted;
        try {
            Cipher cipher = cipher(Cipher.ENCRYPT_MODE, key, nonce);
            cipher.updateAAD(aad(namespace, ownerId, field, secretRevision, activeKeyId));
            encrypted = cipher.doFinal(clear);
        } catch (GeneralSecurityException ex) {
            throw failure(Failure.CRYPTO_UNAVAILABLE);
        }
        int tagStart = encrypted.length - TAG_BYTES;
        ObjectNode out = JSON.createObjectNode();
        out.put("version", VERSION);
        out.put("aadVersion", AAD_VERSION);
        out.put("keyId", activeKeyId);
        out.put("secretRevision", secretRevision);
        out.put("nonce", ENCODER.encodeToString(nonce));
        out.put("ciphertext", ENCODER.encodeToString(Arrays.copyOf(encrypted, tagStart)));
        out.put("tag", ENCODER.encodeToString(Arrays.copyOfRange(encrypted, tagStart, encrypted.length)));
        return JSON.writeValueAsString(out);
    }

    private byte[] decrypt(String namespace, long ownerId, String field, Envelope envelope) {
        SecretKey key = keys.get(envelope.keyId());
        if (key == null) {
            throw failure(Failure.READ_KEY_UNAVAILABLE);
        }
        byte[] sealed = Arrays.copyOf(envelope.ciphertext(), envelope.ciphertext().length + TAG_BYTES);
        System.arraycopy(envelope.tag(), 0, sealed, envelope.ciphertext().length, TAG_BYTES);
        try {
            Cipher cipher = cipher(Cipher.DECRYPT_MODE, key, envelope.nonce());
            cipher.updateAAD(aad(namespace, ownerId, field, envelope.secretRevision(), envelope.keyId()));
            return cipher.doFinal(sealed);
        } catch (AEADBadTagException ex) {
            throw failure(Failure.AUTHENTICATION_FAILED);
        } catch (GeneralSecurityException ex) {
            throw failure(Failure.CRYPTO_UNAVAILABLE);
        }
    }

    private SecretKey requireWriteKey() {
        if (!canSeal()) {
            throw failure(Failure.WRITE_KEY_UNAVAILABLE);
        }
        return keys.get(activeKeyId);
    }

    private static Cipher cipher(int op, SecretKey key, byte[] nonce) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(op, key, new GCMParameterSpec(TAG_BYTES * Byte.SIZE, nonce));
        return cipher;
    }

    private static byte[] aad(String namespace, long ownerId, String field, long secretRevision, String keyId) {
        byte[] domain = namespace.getBytes(StandardCharsets.US_ASCII);
        byte[] column = field.getBytes(StandardCharsets.US_ASCII);
        byte[] key = keyId.getBytes(StandardCharsets.US_ASCII);
        return ByteBuffer.allocate(AAD_MAGIC.length
                        + Integer.BYTES * 5
                        + Long.BYTES * 2
                        + domain.length
                        + column.length
                        + key.length)
                .put(AAD_MAGIC)
                .putInt(VERSION)
                .putInt(AAD_VERSION)
                .putInt(domain.length)
                .put(domain)
                .putLong(ownerId)
                .putInt(column.length)
                .put(column)
                .putLong(secretRevision)
                .putInt(key.length)
                .put(key)
                .array();
    }

    private static Envelope parse(String stored) {
        if (stored == null || stored.length() > MAX_ENVELOPE_CHARS) {
            throw failure(Failure.INVALID_ENVELOPE);
        }
        try {
            JsonNode root = JSON.readTree(stored);
            if (root == null
                    || !root.isObject()
                    || root.size() != 7
                    || readInteger(root, "version") != VERSION
                    || readInteger(root, "aadVersion") != AAD_VERSION) {
                throw failure(Failure.INVALID_ENVELOPE);
            }
            String keyId = readString(root, "keyId");
            long revision = readInteger(root, "secretRevision");
            if (!validKeyId(keyId) || revision < 1) {
                throw failure(Failure.INVALID_ENVELOPE);
            }
            byte[] nonce = DECODER.decode(readString(root, "nonce"));
            byte[] tag = DECODER.decode(readString(root, "tag"));
            byte[] ciphertext = DECODER.decode(readString(root, "ciphertext"));
            if (nonce.length != NONCE_BYTES || tag.length != TAG_BYTES || ciphertext.length > MAX_PLAINTEXT_BYTES) {
                throw failure(Failure.INVALID_ENVELOPE);
            }
            return new Envelope(keyId, revision, nonce, ciphertext, tag);
        } catch (VaultException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            // A parser exception may embed the original envelope. Keep only the safe error classification.
            throw failure(Failure.INVALID_ENVELOPE);
        }
    }

    private static long readInteger(JsonNode root, String field) {
        JsonNode value = root.path(field);
        if (!value.isIntegralNumber()) {
            throw failure(Failure.INVALID_ENVELOPE);
        }
        return Long.parseLong(value.toString());
    }

    private static String readString(JsonNode root, String field) {
        JsonNode value = root.path(field);
        if (!value.isString()) {
            throw failure(Failure.INVALID_ENVELOPE);
        }
        return value.asString();
    }

    private static SecretKey decodeKey(String value) {
        if (value == null || value.length() < 43 || value.length() > 44) {
            throw invalidConfiguration();
        }
        byte[] material;
        try {
            material = Base64.getDecoder().decode(value);
        } catch (IllegalArgumentException ex) {
            throw invalidConfiguration();
        }
        try {
            if (material.length != KEY_BYTES) {
                throw invalidConfiguration();
            }
            return new SecretKeySpec(material, "AES");
        } finally {
            Arrays.fill(material, (byte) 0);
        }
    }

    private static boolean validKeyId(String keyId) {
        return keyId != null && KEY_ID.matcher(keyId).matches();
    }

    private static void validateContext(String namespace, long ownerId, String field) {
        if (ownerId <= 0
                || namespace == null
                || field == null
                || !CONTEXT_TOKEN.matcher(namespace).matches()
                || !CONTEXT_TOKEN.matcher(field).matches()) {
            throw new IllegalArgumentException("Invalid credential context");
        }
    }

    private static IllegalArgumentException invalidConfiguration() {
        return new IllegalArgumentException("Invalid job credential key ring configuration");
    }

    private static VaultException failure(Failure reason) {
        return new VaultException(reason);
    }

    public enum Failure {
        WRITE_KEY_UNAVAILABLE,
        READ_KEY_UNAVAILABLE,
        INVALID_ENVELOPE,
        AUTHENTICATION_FAILED,
        CRYPTO_UNAVAILABLE
    }

    public static final class VaultException extends RuntimeException {
        private final Failure reason;

        private VaultException(Failure reason) {
            super("Credential unavailable");
            this.reason = reason;
        }

        public Failure reason() {
            return reason;
        }
    }

    private record Envelope(String keyId, long secretRevision, byte[] nonce, byte[] ciphertext, byte[] tag) {}
}
