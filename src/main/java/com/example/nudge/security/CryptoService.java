package com.example.nudge.security;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Encrypts notification secrets and creates stable keyed recipient hashes. */
@Component
public final class CryptoService {
    private static final int NONCE_LENGTH = 12;
    private static final int TAG_LENGTH_BITS = 128;
    private static final String HMAC_ALGORITHM = "HmacSHA256";

    private final int keyId;
    private final byte[] encryptionKey;
    private final byte[] hmacSecret;
    private final SecureRandom random = new SecureRandom();

    public CryptoService(@Value("${notify.encryption.key-id:1}") int keyId,
                        @Value("${notify.encryption.key:}") String base64Key,
                        @Value("${notify.key-hmac-secret:}") String hmacSecret) {
        this.keyId = keyId;
        this.encryptionKey = decodeKey(base64Key);
        this.hmacSecret = hmacSecret.getBytes(StandardCharsets.UTF_8);
    }

    /** Encrypts UTF-8 text with AES-GCM and includes the key ID and nonce in the result. */
    public byte[] encrypt(String value) {
        try {
            requireKey(encryptionKey, "NOTIFY_ENC_KEY");
            if (keyId < 1 || keyId > 255) {
                throw new IllegalStateException("NOTIFY_ENC_KEY_ID must be from 1 to 255");
            }
            byte[] nonce = new byte[NONCE_LENGTH];
            random.nextBytes(nonce);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(encryptionKey, "AES"),
                    new GCMParameterSpec(TAG_LENGTH_BITS, nonce));
            byte[] encrypted = cipher.doFinal(value.getBytes(StandardCharsets.UTF_8));
            return ByteBuffer.allocate(1 + nonce.length + encrypted.length)
                    .put((byte) keyId).put(nonce).put(encrypted).array();
        } catch (Exception exception) {
            throw new IllegalStateException("Unable to encrypt notification data", exception);
        }
    }

    /** Decrypts a value produced by {@link #encrypt(String)}. */
    public String decrypt(byte[] value) {
        if (value == null || value.length < 1 + NONCE_LENGTH + 16) {
            throw new IllegalArgumentException("Invalid encrypted value");
        }
        int encryptedKeyId = Byte.toUnsignedInt(value[0]);
        if (encryptedKeyId != keyId) {
            throw new IllegalStateException("Encrypted value uses key ID " + encryptedKeyId);
        }
        try {
            requireKey(encryptionKey, "NOTIFY_ENC_KEY");
            byte[] nonce = new byte[NONCE_LENGTH];
            System.arraycopy(value, 1, nonce, 0, NONCE_LENGTH);
            byte[] encrypted = new byte[value.length - 1 - NONCE_LENGTH];
            System.arraycopy(value, 1 + NONCE_LENGTH, encrypted, 0, encrypted.length);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(encryptionKey, "AES"),
                    new GCMParameterSpec(TAG_LENGTH_BITS, nonce));
            return new String(cipher.doFinal(encrypted), StandardCharsets.UTF_8);
        } catch (Exception exception) {
            throw new IllegalStateException("Unable to decrypt notification data", exception);
        }
    }

    /** Produces a deterministic HMAC for suppression checks without storing the recipient itself. */
    public byte[] recipientHash(String recipient) {
        try {
            requireKey(hmacSecret, "NOTIFY_KEY_HMAC_SECRET");
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(hmacSecret, HMAC_ALGORITHM));
            return mac.doFinal(recipient.getBytes(StandardCharsets.UTF_8));
        } catch (Exception exception) {
            throw new IllegalStateException("Unable to hash recipient", exception);
        }
    }

    /** Computes an unkeyed SHA-256 digest for non-secret request fingerprints. */
    public static byte[] sha256(byte[] value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value);
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    private static byte[] decodeKey(String value) {
        if (value == null || value.isBlank()) {
            return new byte[0];
        }
        try {
            byte[] key = Base64.getDecoder().decode(value);
            if (key.length != 32) {
                throw new IllegalArgumentException("NOTIFY_ENC_KEY must decode to 32 bytes");
            }
            return key;
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException("NOTIFY_ENC_KEY must be valid base64 for 32 bytes", exception);
        }
    }

    private static void requireKey(byte[] key, String name) {
        if (key.length < 32) {
            throw new IllegalStateException(name + " must be configured with at least 32 bytes");
        }
    }
}
