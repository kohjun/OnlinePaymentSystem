package com.example.payment.infrastructure.security;

import com.example.payment.infrastructure.gateway.TossPayoutsProperties;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;

/**
 * 판매자 정산 계좌와 구매자 환불 계좌의 계좌번호 암호화. 토스 보안 키를 교체해도 저장된 번호를 읽을 수 있도록 전용 키를 쓴다.
 *
 * v1은 토스 보안 키(없으면 개발용 키)로 암호화한 이전 형식이다. 읽기만 하고, 새로 쓸 때는 항상 v2로 쓴다.
 */
@Component
public class PayoutAccountNumberCipher {

    private static final String LEGACY_PREFIX = "v1:";
    private static final String CURRENT_PREFIX = "v2:";
    private static final String DEVELOPMENT_SEED = "everysale-dev-payout-account-key-v1";
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;

    private final SecureRandom random = new SecureRandom();
    private final byte[] key;
    private final TossPayoutsProperties tossProperties;

    public PayoutAccountNumberCipher(
            @Value("${app.payout.account-encryption-key:}") String configuredKey,
            TossPayoutsProperties tossProperties
    ) {
        this.tossProperties = tossProperties;
        if (configuredKey == null || configuredKey.isBlank()) {
            // 개발 환경에서만 쓴다. 운영 준비도 점검이 전용 키 없는 기동을 막는다.
            this.key = developmentKey();
        } else if (isValidKey(configuredKey)) {
            this.key = HexFormat.of().parseHex(configuredKey.trim());
        } else {
            throw new IllegalStateException("app.payout.account-encryption-key must be 64 hexadecimal characters.");
        }
    }

    public static boolean isValidKey(String candidate) {
        return candidate != null && candidate.trim().matches("[0-9a-fA-F]{64}");
    }

    public String encrypt(String accountNumber) {
        try {
            byte[] iv = new byte[IV_BYTES];
            random.nextBytes(iv);
            byte[] encrypted = crypt(Cipher.ENCRYPT_MODE, key, iv, accountNumber.getBytes(StandardCharsets.UTF_8));
            byte[] combined = Arrays.copyOf(iv, iv.length + encrypted.length);
            System.arraycopy(encrypted, 0, combined, iv.length, encrypted.length);
            return CURRENT_PREFIX + Base64.getEncoder().encodeToString(combined);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Failed to protect payout account number", e);
        }
    }

    /** 저장된 번호를 읽는다. 형식이 다르거나 키가 맞지 않으면 null이며, 계좌 주인에게 다시 입력받아야 한다. */
    public String decrypt(String ciphertext) {
        if (ciphertext == null) {
            return null;
        }
        if (ciphertext.startsWith(CURRENT_PREFIX)) {
            return open(ciphertext.substring(CURRENT_PREFIX.length()), key);
        }
        if (isLegacy(ciphertext)) {
            String body = ciphertext.substring(LEGACY_PREFIX.length());
            String tossKey = tossProperties != null ? tossProperties.getSecurityKey() : null;
            String opened = isValidKey(tossKey) ? open(body, HexFormat.of().parseHex(tossKey.trim())) : null;
            return opened != null ? opened : open(body, developmentKey());
        }
        return null;
    }

    public boolean isLegacy(String ciphertext) {
        return ciphertext != null && ciphertext.startsWith(LEGACY_PREFIX);
    }

    private static String open(String encoded, byte[] key) {
        try {
            byte[] combined = Base64.getDecoder().decode(encoded);
            if (combined.length <= IV_BYTES) {
                return null;
            }
            byte[] plain = crypt(Cipher.DECRYPT_MODE, key, Arrays.copyOf(combined, IV_BYTES),
                    Arrays.copyOfRange(combined, IV_BYTES, combined.length));
            return new String(plain, StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            return null;
        }
    }

    private static byte[] crypt(int mode, byte[] key, byte[] iv, byte[] input) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BITS, iv));
        return cipher.doFinal(input);
    }

    private static byte[] developmentKey() {
        try {
            return MessageDigest.getInstance("SHA-256").digest(DEVELOPMENT_SEED.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
