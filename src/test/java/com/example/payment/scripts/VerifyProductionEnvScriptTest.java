package com.example.payment.scripts;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** 배포 전에 돌리는 환경 검사 스크립트를 실제 PowerShell로 실행한다. PowerShell이 없는 환경에서는 건너뛴다. */
class VerifyProductionEnvScriptTest {

    private static final Path SCRIPT = Path.of("scripts", "verify-production-env.ps1");
    private static final String TOSS_SECURITY_KEY = "0123456789abcdef".repeat(4);
    private static final String ACCOUNT_KEY = "fedcba9876543210".repeat(4);

    private static String powershell;

    @BeforeAll
    static void findPowerShell() {
        powershell = Stream.of("pwsh", "powershell.exe").filter(VerifyProductionEnvScriptTest::runs).findFirst().orElse(null);
        assumeTrue(powershell != null, "PowerShell is not installed");
    }

    @Test
    void acceptsACompleteTossPayoutsEnvironment() throws Exception {
        Result result = run(Map.of());
        assertEquals(0, result.exitCode(), result.output());
    }

    @ParameterizedTest
    @CsvSource({
            "PAYOUT_TOSS_SECRET_KEY,,is required",
            "PAYOUT_TOSS_SECRET_KEY,test_sk_abc123,must be a Toss live secret key",
            "PAYOUT_TOSS_SECRET_KEY,live_ck_abc123,must be a Toss live secret key",
            "PAYOUT_TOSS_SECRET_KEY,live_sk_replace_me,must be a Toss live secret key",
            "PAYOUT_TOSS_SECURITY_KEY,,is required",
            "PAYOUT_TOSS_SECURITY_KEY,replace_with_64_hex_security_key,must be the 64-character hexadecimal",
            "PAYOUT_TOSS_SECURITY_KEY,0123456789abcdef,must be the 64-character hexadecimal",
            "PAYOUT_TOSS_MODE,,is required",
            "PAYOUT_TOSS_MODE,test,must be live",
            "PAYOUT_ACCOUNT_ENCRYPTION_KEY,,is required",
            "PAYOUT_ACCOUNT_ENCRYPTION_KEY,replace_with_another_64_hex_key,must contain 64 hexadecimal characters",
            "PAYOUT_ACCOUNT_ENCRYPTION_KEY,0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF,must differ from PAYOUT_TOSS_SECURITY_KEY"
    })
    void refusesAnUnsafePayoutSetting(String name, String value, String message) throws Exception {
        Result result = run(Map.of(name, value == null ? "" : value));

        assertEquals(1, result.exitCode(), result.output());
        assertTrue(result.output().contains(name + " " + message), result.output());
        // 검사 결과는 배포 로그에 남으므로 값 자체를 출력하면 안 된다.
        assertTrue(value == null || "test".equals(value) || !result.output().contains(value), result.output());
    }

    @Test
    void tossKeysAreNotRequiredForAnotherProvider() throws Exception {
        Result result = run(Map.of("PAYOUT_TRANSFER_PROVIDER", "OTHER_BANK",
                "PAYOUT_TOSS_SECRET_KEY", "", "PAYOUT_TOSS_SECURITY_KEY", "", "PAYOUT_TOSS_MODE", ""));

        assertEquals(0, result.exitCode(), result.output());
        assertFalse(result.output().contains("PAYOUT_TOSS"), result.output());
    }

    private static Result run(Map<String, String> overrides) throws Exception {
        ProcessBuilder builder = new ProcessBuilder(
                powershell, "-NoProfile", "-NonInteractive", "-File", SCRIPT.toString()).redirectErrorStream(true);
        Map<String, String> values = new HashMap<>(completeEnvironment());
        values.putAll(overrides);
        // 실행하는 컴퓨터에 남아 있는 설정이 결과를 바꾸지 않게 한다.
        builder.environment().keySet().removeIf(name -> name.startsWith("MEDIA_") || name.startsWith("PAYOUT_"));
        values.forEach((name, value) -> {
            if (value.isEmpty()) builder.environment().remove(name);
            else builder.environment().put(name, value);
        });
        Path output = Files.createTempFile("verify-production-env", ".log");
        try {
            int exitCode = builder.redirectOutput(output.toFile()).start().waitFor();
            return new Result(exitCode, Files.readString(output, StandardCharsets.UTF_8));
        } finally {
            Files.deleteIfExists(output);
        }
    }

    private static Map<String, String> completeEnvironment() {
        Map<String, String> values = new HashMap<>();
        values.put("DATABASE_URL", "jdbc:postgresql://db.everysale.test:5432/payment");
        values.put("DATABASE_USERNAME", "app");
        values.put("DATABASE_PASSWORD", "secret");
        values.put("REDIS_HOST", "redis.everysale.test");
        values.put("KAFKA_BOOTSTRAP_SERVERS", "kafka.everysale.test:9092");
        values.put("TEMPORAL_TARGET", "temporal.everysale.test:7233");
        values.put("OIDC_ISSUER_URI", "https://id.everysale.test");
        values.put("OIDC_AUDIENCE", "everysale");
        values.put("OIDC_AUTHORIZATION_URI", "https://id.everysale.test/authorize");
        values.put("OIDC_TOKEN_URI", "https://id.everysale.test/token");
        values.put("OIDC_CLIENT_ID", "web");
        values.put("EVERYSALE_TENANT_ID", "everysale");
        values.put("CORS_ALLOWED_ORIGINS", "https://everysale.test");
        values.put("TOSS_CLIENT_KEY", "live_ck_abc");
        values.put("TOSS_SECRET_KEY", "live_sk_abc");
        values.put("TOSS_WEBHOOK_PATH_TOKEN", "t".repeat(32));
        values.put("PAYOUT_TRANSFER_PROVIDER", "TOSS_PAYOUTS");
        values.put("PAYOUT_TRANSFER_ADAPTER_ENABLED", "true");
        values.put("PAYOUT_TOSS_SECRET_KEY", "live_sk_payout123");
        values.put("PAYOUT_TOSS_SECURITY_KEY", TOSS_SECURITY_KEY);
        values.put("PAYOUT_TOSS_MODE", "live");
        values.put("PAYOUT_ACCOUNT_ENCRYPTION_KEY", ACCOUNT_KEY);
        values.put("MEDIA_STORAGE_PROVIDER", "S3");
        values.put("MEDIA_S3_BUCKET", "everysale-media");
        values.put("MEDIA_S3_REGION", "ap-northeast-2");
        values.put("MEDIA_S3_ENCRYPTION", "AES256");
        values.put("MEDIA_MALWARE_SCAN_PROVIDER", "CLAMAV");
        values.put("MEDIA_MALWARE_SCAN_VALIDATE_ON_STARTUP", "true");
        values.put("MEDIA_CLAMAV_HOST", "clamav.everysale.test");
        values.put("MEDIA_CLAMAV_PORT", "3310");
        return values;
    }

    private static boolean runs(String command) {
        try {
            return new ProcessBuilder(List.of(command, "-NoProfile", "-Command", "exit 0"))
                    .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor() == 0;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private record Result(int exitCode, String output) {
    }
}
