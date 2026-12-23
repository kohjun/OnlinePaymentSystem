package com.example.payment.infrastructure.security;

import com.example.payment.infrastructure.gateway.TossPayoutsProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class PayoutAccountNumberCipherTest {

    private static final String ACCOUNT_KEY = "ab".repeat(32);
    private static final String TOSS_KEY = "cd".repeat(32);

    @Test
    void storedNumberSurvivesATossKeyRotation() {
        String stored = new PayoutAccountNumberCipher(ACCOUNT_KEY, toss(TOSS_KEY)).encrypt("110456789012");

        assertTrue(stored.startsWith("v2:"));
        assertFalse(stored.contains("110456789012"));
        assertEquals("110456789012", new PayoutAccountNumberCipher(ACCOUNT_KEY, toss("12".repeat(32))).decrypt(stored));
        // 토스 보안 키만 아는 쪽은 읽을 수 없다.
        assertNull(new PayoutAccountNumberCipher(TOSS_KEY, toss(TOSS_KEY)).decrypt(stored));
    }

    @Test
    void sameNumberIsNeverStoredTheSameWay() {
        PayoutAccountNumberCipher cipher = new PayoutAccountNumberCipher(ACCOUNT_KEY, toss(TOSS_KEY));
        assertNotEquals(cipher.encrypt("110456789012"), cipher.encrypt("110456789012"));
    }

    @Test
    void oldFormatIsReadWithTheTossKeyOrTheDevelopmentKey() throws Exception {
        PayoutAccountNumberCipher cipher = new PayoutAccountNumberCipher(ACCOUNT_KEY, toss(TOSS_KEY));
        String developmentKey = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest("everysale-dev-payout-account-key-v1".getBytes(StandardCharsets.UTF_8)));

        assertTrue(cipher.isLegacy(legacyCiphertext("1", TOSS_KEY)));
        assertEquals("110456789012", cipher.decrypt(legacyCiphertext("110456789012", TOSS_KEY)));
        assertEquals("110456789012", cipher.decrypt(legacyCiphertext("110456789012", developmentKey)));
        assertNull(cipher.decrypt(legacyCiphertext("110456789012", "ef".repeat(32))));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "110456789012", "v2:", "v2:not-base64!", "v2:AAAA", "v3:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"})
    void unreadableValueIsNeverReturnedAsAnAccountNumber(String stored) {
        assertNull(new PayoutAccountNumberCipher(ACCOUNT_KEY, toss(TOSS_KEY)).decrypt(stored));
    }

    @ParameterizedTest
    @ValueSource(strings = {"short", "replace_with_another_64_hex_key", "zz"})
    void malformedKeyStopsTheApplication(String key) {
        assertThrows(IllegalStateException.class, () -> new PayoutAccountNumberCipher(key, toss(TOSS_KEY)));
    }

    @Test
    void developmentWorksWithoutAConfiguredKey() {
        PayoutAccountNumberCipher cipher = new PayoutAccountNumberCipher("", new TossPayoutsProperties());
        assertEquals("110456789012", cipher.decrypt(cipher.encrypt("110456789012")));
    }

    /** V55 이전 코드가 저장하던 형식. */
    public static String legacyCiphertext(String accountNumber, String hexKey) {
        try {
            byte[] iv = new byte[12];
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(HexFormat.of().parseHex(hexKey), "AES"),
                    new GCMParameterSpec(128, iv));
            byte[] encrypted = cipher.doFinal(accountNumber.getBytes(StandardCharsets.UTF_8));
            return "v1:" + Base64.getEncoder().encodeToString(
                    ByteBuffer.allocate(iv.length + encrypted.length).put(iv).put(encrypted).array());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static TossPayoutsProperties toss(String securityKey) {
        TossPayoutsProperties properties = new TossPayoutsProperties();
        properties.setSecurityKey(securityKey);
        return properties;
    }
}
