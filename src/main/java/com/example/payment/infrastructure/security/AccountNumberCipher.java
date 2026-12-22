package com.example.payment.infrastructure.security;

import com.example.payment.infrastructure.gateway.TossPayoutsProperties;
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

/** 판매자 정산 계좌와 구매자 환불 계좌의 계좌번호를 저장할 때 쓰는 암호화. */
@Component
public class AccountNumberCipher {

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final String DEFAULT_LOCAL_WRAPPING_SEED = "everysale-dev-payout-account-key-v1";
    private static final String VERSION_PREFIX = "v1:";
    private static final int IV_BYTES = 12;

    private final TossPayoutsProperties properties;

    public AccountNumberCipher(TossPayoutsProperties properties) {
        this.properties = properties;
    }

    public String encrypt(String plainDigits) {
        try {
            byte[] iv = new byte[IV_BYTES];
            SECURE_RANDOM.nextBytes(iv);
            byte[] encrypted = cipher(Cipher.ENCRYPT_MODE, iv).doFinal(plainDigits.getBytes(StandardCharsets.UTF_8));
            byte[] combined = Arrays.copyOf(iv, iv.length + encrypted.length);
            System.arraycopy(encrypted, 0, combined, iv.length, encrypted.length);
            return VERSION_PREFIX + Base64.getEncoder().encodeToString(combined);
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("Failed to protect account number", failure);
        }
    }

    /** @return 복호화한 계좌번호. 저장된 값이 없으면 null */
    public String decrypt(String ciphertext) {
        if (ciphertext == null || !ciphertext.startsWith(VERSION_PREFIX)) {
            return null;
        }
        try {
            byte[] combined = Base64.getDecoder().decode(ciphertext.substring(VERSION_PREFIX.length()));
            byte[] iv = Arrays.copyOf(combined, IV_BYTES);
            return new String(cipher(Cipher.DECRYPT_MODE, iv)
                    .doFinal(combined, IV_BYTES, combined.length - IV_BYTES), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException failure) {
            throw new IllegalStateException("Stored account number could not be decrypted", failure);
        }
    }

    /** 저장소에 공개된 개발용 키가 아니라 설정한 키로 암호화하는지. */
    public boolean usesConfiguredKey() {
        String hex = properties != null ? properties.getSecurityKey() : null;
        return hex != null && hex.trim().matches("^[0-9a-fA-F]{64}$");
    }

    private Cipher cipher(int mode, byte[] iv) throws GeneralSecurityException {
        byte[] key = usesConfiguredKey()
                ? HexFormat.of().parseHex(properties.getSecurityKey().trim())
                : MessageDigest.getInstance("SHA-256")
                        .digest(DEFAULT_LOCAL_WRAPPING_SEED.getBytes(StandardCharsets.UTF_8));
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
        return cipher;
    }
}
