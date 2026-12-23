package com.example.payment;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** V55는 아직 보내지 않은 정산만 원 단위로 고치고, 이미 보낸 기록과 등록된 셀러는 건드리지 않아야 한다. */
@Tag("integration")
@Testcontainers(disabledWithoutDocker = true)
class PayoutProviderContractMigrationTest {

    @Container
    private static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"));

    @Test
    void keepsSentRecordsAndPreparesUnsentPayoutsForTheProviderContract() {
        migrateTo("54");
        withDatabase(jdbc -> {
            // 셀러와 판매 이력은 이 마이그레이션과 무관하므로 외래 키 검사 없이 필요한 행만 넣는다.
            jdbc.execute("set session_replication_role = replica");
            payout(jdbc, "HELD", "HELD", "10005.00", "330.17", "1000.50", "133.07", "8541.26");
            payout(jdbc, "READY", "READY_FOR_RELEASE", "10005.00", "330.17", "1000.50", "133.07", "8541.26");
            payout(jdbc, "WHOLE", "READY_FOR_RELEASE", "10000.00", "330.00", "1000.00", "133.00", "8537.00");
            payout(jdbc, "SENT", "READY_FOR_RELEASE", "10005.00", "330.17", "1000.50", "133.07", "8541.26");
            payout(jdbc, "RELEASED", "RELEASED", "10005.00", "330.17", "1000.50", "133.07", "8541.26");
            payout(jdbc, "FRACTIONAL-GROSS", "HELD", "10005.50", "330.17", "1000.55", "133.07", "8541.71");
            // 수수료를 올리면 판매액을 넘는 아주 작은 거래도 정산액이 음수가 되지 않는다.
            payout(jdbc, "TINY", "HELD", "1.00", "0.60", "0.10", "0.07", "0.23");
            transfer(jdbc, "T-SENT", "SENT", "seller-payout:SENT", "UNKNOWN");

            account(jdbc, "NEW", null);
            account(jdbc, "BLANK", "");
            account(jdbc, "REGISTERED", "toss-seller-1");
        });

        migrateTo("55");

        withDatabase(jdbc -> {
            for (String unsent : new String[]{"HELD", "READY"}) {
                assertEquals("330.00/1001.00/133.00/8541.00", amounts(jdbc, unsent));
            }
            assertEquals("330.00/1000.00/133.00/8537.00", amounts(jdbc, "WHOLE"));
            for (String untouched : new String[]{"SENT", "RELEASED"}) {
                assertEquals("330.17/1000.50/133.07/8541.26", amounts(jdbc, untouched));
            }
            assertEquals("330.17/1000.55/133.07/8541.71", amounts(jdbc, "FRACTIONAL-GROSS"));
            assertEquals("1.00/0.00/0.00/0.00", amounts(jdbc, "TINY"));

            String first = refSellerId(jdbc, "NEW");
            assertTrue(first.matches("ES[0-9A-F]{18}"), first);
            assertTrue(refSellerId(jdbc, "BLANK").matches("ES[0-9A-F]{18}"));
            assertNotEquals(first, refSellerId(jdbc, "BLANK"));
            // 이미 등록된 셀러의 refSellerId는 예전 규칙으로 만들어졌다. 새 값을 적으면 실제 등록값과 달라진다.
            assertNull(refSellerId(jdbc, "REGISTERED"));

            jdbc.execute("set session_replication_role = replica");
            assertThrows(DuplicateKeyException.class,
                    () -> transfer(jdbc, "T-SECOND", "SENT", "seller-payout:SENT:r2", "PROCESSING"));
            assertThrows(DataIntegrityViolationException.class, () -> jdbc.update(
                    "update seller_payout_transfers set superseded_at = now() where transfer_id = 'T-SENT'"));
            jdbc.update("update seller_payout_transfers set status = 'FAILED', superseded_at = now(),"
                    + " resent_by = 'ops', resend_note = '잔액 확인' where transfer_id = 'T-SENT'");
            transfer(jdbc, "T-SECOND", "SENT", "seller-payout:SENT:r2", "PROCESSING");
            assertThrows(DuplicateKeyException.class, () -> jdbc.update(
                    "update seller_payout_accounts set ref_seller_id = ? where seller_id = 'REGISTERED'", first));
        });
    }

    private static void payout(JdbcTemplate jdbc, String id, String status, String gross, String pgFee,
                               String platformFee, String vat, String net) {
        jdbc.update("insert into seller_payouts (payout_id, seller_id, source_type, source_id, gross_amount, pg_fee,"
                        + " platform_fee, fee_vat, net_amount, status, created_at)"
                        + " values (?, 'SELLER', 'TEST', ?, ?::numeric, ?::numeric, ?::numeric, ?::numeric, ?::numeric, ?, now())",
                id, id, gross, pgFee, platformFee, vat, net, status);
    }

    private static void transfer(JdbcTemplate jdbc, String id, String payoutId, String key, String status) {
        jdbc.update("insert into seller_payout_transfers (transfer_id, payout_id, idempotency_key, amount, currency,"
                + " status, provider, created_at, updated_at)"
                + " values (?, ?, ?, 8541.26, 'KRW', ?, 'TOSS_PAYOUTS', now(), now())", id, payoutId, key, status);
    }

    private static void account(JdbcTemplate jdbc, String sellerId, String providerSellerId) {
        jdbc.update("insert into seller_payout_accounts (payout_account_id, seller_id, account_ref, bank_code, bank_name,"
                + " account_holder_name, account_last4, status, submitted_at, created_at, provider_seller_id)"
                + " values (?, ?, 'ref', '088', '신한은행', '예금주', '1234', 'VERIFIED', now(), now(), ?)",
                "ACC-" + sellerId, sellerId, providerSellerId);
    }

    private static String amounts(JdbcTemplate jdbc, String payoutId) {
        return jdbc.queryForObject("select concat_ws('/', pg_fee, platform_fee, fee_vat, net_amount)"
                + " from seller_payouts where payout_id = ?", String.class, payoutId);
    }

    private static String refSellerId(JdbcTemplate jdbc, String sellerId) {
        return jdbc.queryForObject("select ref_seller_id from seller_payout_accounts where seller_id = ?",
                String.class, sellerId);
    }

    private static void withDatabase(Consumer<JdbcTemplate> work) {
        SingleConnectionDataSource dataSource = new SingleConnectionDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword(), true);
        try {
            work.accept(new JdbcTemplate(dataSource));
        } finally {
            dataSource.destroy();
        }
    }

    private static void migrateTo(String version) {
        Flyway.configure().dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration").target(version).load().migrate();
    }
}
