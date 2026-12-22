package com.example.payment.infrastructure.gateway;

import com.nimbusds.jose.EncryptionMethod;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWEAlgorithm;
import com.nimbusds.jose.JWEHeader;
import com.nimbusds.jose.JWEObject;
import com.nimbusds.jose.Payload;
import com.nimbusds.jose.crypto.DirectDecrypter;
import com.nimbusds.jose.crypto.DirectEncrypter;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.text.ParseException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.UUID;

/**
 * Toss Payments API v2 JWE (alg=dir, enc=A256GCM) codec.
 */
@Component
@RequiredArgsConstructor
public class TossPayoutJweCodec {

    private static final HexFormat HEX = HexFormat.of();
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private final ObjectMapper objectMapper;

    public static String generateSandboxHexKey() {
        byte[] bytes = new byte[32];
        SECURE_RANDOM.nextBytes(bytes);
        return HEX.formatHex(bytes);
    }

    public boolean isValidSecurityKey(String hexKey) {
        if (hexKey == null) {
            return false;
        }
        String trimmed = hexKey.trim();
        if (trimmed.length() != 64) {
            return false;
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            boolean hex = (c >= '0' && c <= '9')
                    || (c >= 'a' && c <= 'f')
                    || (c >= 'A' && c <= 'F');
            if (!hex) {
                return false;
            }
        }
        return true;
    }

    public byte[] decodeHexKey(String hexKey) {
        if (!isValidSecurityKey(hexKey)) {
            throw new IllegalArgumentException("Toss Payouts v2 securityKey must be a 64-character hex string (32 bytes)");
        }
        return HEX.parseHex(hexKey.trim());
    }

    public String encrypt(Object body, String hexSecurityKey) {
        byte[] keyBytes = decodeHexKey(hexSecurityKey);
        String jsonPayload = serializePayload(body);
        String iat = OffsetDateTime.now(ZoneOffset.of("+09:00"))
                .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
        String nonce = UUID.randomUUID().toString();
        JWEHeader header = new JWEHeader.Builder(JWEAlgorithm.DIR, EncryptionMethod.A256GCM)
                .customParam("iat", iat)
                .customParam("nonce", nonce)
                .build();
        JWEObject jweObject = new JWEObject(header, new Payload(jsonPayload.getBytes(StandardCharsets.UTF_8)));
        try {
            jweObject.encrypt(new DirectEncrypter(keyBytes));
            return jweObject.serialize();
        } catch (JOSEException e) {
            throw new IllegalStateException("Failed to encrypt Toss Payouts v2 JWE payload", e);
        }
    }

    public String decryptToJson(String rawResponse, String hexSecurityKey) {
        if (rawResponse == null || rawResponse.isBlank()) {
            return "";
        }
        String trimmed = rawResponse.trim();
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            return trimmed;
        }
        byte[] keyBytes = decodeHexKey(hexSecurityKey);
        try {
            JWEObject jweObject = JWEObject.parse(trimmed);
            jweObject.decrypt(new DirectDecrypter(keyBytes));
            return jweObject.getPayload().toString();
        } catch (ParseException | JOSEException e) {
            throw new IllegalStateException("Failed to decrypt Toss Payouts v2 JWE payload", e);
        }
    }

    public JsonNode decryptEnvelope(String rawResponse, String hexSecurityKey) {
        String json = decryptToJson(rawResponse, hexSecurityKey);
        if (json.isBlank()) {
            return objectMapper.createObjectNode();
        }
        try {
            return objectMapper.readTree(json);
        } catch (JacksonException e) {
            throw new IllegalStateException("Failed to parse decrypted Toss Payouts v2 JSON payload", e);
        }
    }

    /**
     * 실패 응답에서 code와 message가 든 노드를 꺼낸다. v2는 {@code {version, traceId, error: {code, message}}}로 답한다.
     * 봉투 없이 오는 오류도 읽는다.
     */
    public JsonNode decryptError(String rawResponse, String hexSecurityKey) {
        JsonNode root = decryptEnvelope(rawResponse, hexSecurityKey);
        JsonNode body = root.path("entityBody").isObject() ? root.get("entityBody") : root;
        for (JsonNode holder : new JsonNode[]{root, body}) {
            if (holder.path("error").isObject()) {
                return holder.get("error");
            }
        }
        return body;
    }

    private String serializePayload(Object body) {
        if (body == null) {
            return "{}";
        }
        if (body instanceof String text) {
            return text;
        }
        try {
            return objectMapper.writeValueAsString(body);
        } catch (JacksonException e) {
            throw new IllegalStateException("Failed to serialize Toss Payouts v2 request payload", e);
        }
    }
}
