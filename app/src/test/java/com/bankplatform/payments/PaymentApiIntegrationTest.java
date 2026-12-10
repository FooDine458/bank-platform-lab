package com.bankplatform.payments;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.HttpClientErrorException;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end test against a real PostgreSQL container: the Spring context starts
 * exactly as it does in Kubernetes (Flyway migrations, JPA, actuators) and the
 * endpoints are called over HTTP.
 *
 * why: this class exists because two production bugs shipped without any test
 * noticing — every balance read returned 500 (a locked query outside a
 * transaction) and an unknown account returned 500 instead of 404. Both are
 * visible here, and neither is visible to the Mockito unit tests, which never
 * open a real connection.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class PaymentApiIntegrationTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16");

    // why: point the application at the container before the context starts.
    // @DynamicPropertySource is used rather than @ServiceConnection so the test
    // does not depend on which Spring Boot module hosts that annotation.
    @DynamicPropertySource
    static void postgresProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired
    private TestRestTemplate rest;

    record BalanceView(String accountNumber, BigDecimal balance) {}

    record TransactionView(String accountNumber, BigDecimal balance, List<TransactionItem> transactions) {}

    record TransactionItem(String reference, String counterparty, String direction, BigDecimal amount,
                           String currency, String status, LocalDateTime occurredAt) {}

    record TransferView(String reference, String status) {}

    @Test
    void balanceIsReadable() {
        // why: this is the request that returned 500 before the fix — a plain read
        // must work without any transaction of its own.
        ResponseEntity<BalanceView> response =
                rest.getForEntity("/api/v1/accounts/KHQR-0001/balance", BalanceView.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().accountNumber()).isEqualTo("KHQR-0001");
        assertThat(response.getBody().balance()).isNotNull();
    }

    @Test
    void unknownAccountIsNotFound() {
        // why: previously an unhandled AccountNotFoundException became a 500.
        ResponseEntity<String> response;
        try {
            response = rest.getForEntity("/api/v1/accounts/NO-SUCH-ACCOUNT/balance", String.class);
        } catch (HttpClientErrorException.NotFound notFound) {
            response = new ResponseEntity<>(notFound.getResponseBodyAsString(), notFound.getStatusCode());
        }

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(response.getBody()).contains("NO-SUCH-ACCOUNT");
    }

    @Test
    void transferIsReflectedInBalanceAndInBothHistories() {
        BigDecimal before = balance("KHQR-0001");

        TransferView transfer = rest.postForObject(
                "/api/v1/transfers",
                Map.of("fromAccount", "KHQR-0001", "toAccount", "KHQR-0002",
                        "amount", 10.00, "reference", "IT-101"),
                TransferView.class);

        assertThat(transfer).isNotNull();
        assertThat(transfer.status()).isEqualTo("COMPLETED");

        // why: the audit row and the balance change must be atomic — if they ever
        // drift apart the money movement is not trustworthy.
        assertThat(balance("KHQR-0001")).isEqualByComparingTo(before.subtract(new BigDecimal("10.00")));

        TransactionItem outgoing = item("KHQR-0001", "IT-101");
        assertThat(outgoing.direction()).isEqualTo("DEBIT");
        assertThat(outgoing.counterparty()).isEqualTo("KHQR-0002");
        assertThat(outgoing.amount()).isEqualByComparingTo(new BigDecimal("10.00"));
        assertThat(outgoing.occurredAt()).isNotNull();

        TransactionItem incoming = item("KHQR-0002", "IT-101");
        assertThat(incoming.direction()).isEqualTo("CREDIT");
        assertThat(incoming.counterparty()).isEqualTo("KHQR-0001");
    }

    @Test
    void transferToAnUnknownAccountIsRejected() {
        ResponseEntity<String> response = rest.postForEntity(
                "/api/v1/transfers",
                Map.of("fromAccount", "KHQR-0001", "toAccount", "NO-SUCH-ACCOUNT",
                        "amount", 1.00, "reference", "IT-404"),
                String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void duplicateReferenceIsRejectedWithoutDebitingTwice() {
        // why: regression test for a double spend. The reference is the primary
        // key of the audit table, but Transaction has no @Version, so save()
        // merged the existing row instead of inserting: the second request with
        // the same reference debited the account again and history still showed
        // one row. Balances and audit must agree, or neither is trustworthy.
        BigDecimal before = balance("KHQR-0001");

        ResponseEntity<TransferView> first = rest.postForEntity(
                "/api/v1/transfers",
                Map.of("fromAccount", "KHQR-0001", "toAccount", "KHQR-0002",
                        "amount", 3.00, "reference", "IT-DUP"),
                TransferView.class);
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.CREATED);

        BigDecimal afterFirst = balance("KHQR-0001");
        assertThat(afterFirst).isEqualByComparingTo(before.subtract(new BigDecimal("3.00")));

        ResponseEntity<String> second = rest.postForEntity(
                "/api/v1/transfers",
                Map.of("fromAccount", "KHQR-0001", "toAccount", "KHQR-0002",
                        "amount", 3.00, "reference", "IT-DUP"),
                String.class);

        // why: 409, and — the part that actually matters — no second debit and
        // still exactly one audit row.
        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(balance("KHQR-0001")).isEqualByComparingTo(afterFirst);
        assertThat(historyCount("KHQR-0001", "IT-DUP")).isEqualTo(1);
    }

    @Test
    void overdraftIsRejectedWithoutChangingBalances() {
        BigDecimal fromBefore = balance("KHQR-0002");
        BigDecimal toBefore = balance("KHQR-0001");

        ResponseEntity<String> response = rest.postForEntity(
                "/api/v1/transfers",
                Map.of("fromAccount", "KHQR-0002", "toAccount", "KHQR-0001",
                        "amount", 999999, "reference", "IT-OD"),
                String.class);

        // why: this was a 500 until InsufficientFundsException got a handler —
        // the server claiming it was broken for a normal business rejection.
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(response.getBody()).contains("Insufficient funds");
        assertThat(balance("KHQR-0002")).isEqualByComparingTo(fromBefore);
        assertThat(balance("KHQR-0001")).isEqualByComparingTo(toBefore);
        assertThat(historyCount("KHQR-0002", "IT-OD")).isZero();
    }

    @Test
    void rootPageRendersTheLiveAccounts() {
        // why: opening http://localhost:8080/ in a browser used to return
        // Spring's Whitelabel 404 — a dead end that looks like a broken service
        // in a demo. The page must be HTML and must show real database state.
        ResponseEntity<String> response = rest.getForEntity("/", String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getHeaders().getContentType())
                .isNotNull()
                .matches(type -> type.isCompatibleWith(MediaType.TEXT_HTML));
        assertThat(response.getBody())
                .contains("KHQR-0001")
                .contains("KHQR-0002")
                .contains("/actuator/prometheus")
                .contains("/api/v1/transfers");
    }

    @Test
    void invalidTransfersAreRejectedWithBadRequest() {
        // why: each of these returned 500 before TransferValidationException had
        // a handler — malformed input must never look like a server fault.
        assertBadRequest(Map.of("toAccount", "KHQR-0002", "amount", 1.00, "reference", "IT-V1"));
        assertBadRequest(Map.of("fromAccount", "KHQR-0001", "toAccount", "KHQR-0002",
                "amount", 1.00));
        assertBadRequest(Map.of("fromAccount", "KHQR-0001", "toAccount", "KHQR-0002",
                "amount", 0, "reference", "IT-V3"));
        assertBadRequest(Map.of("fromAccount", "KHQR-0001", "toAccount", "KHQR-0002",
                "amount", -5, "reference", "IT-V4"));
        assertBadRequest(Map.of("fromAccount", "KHQR-0001", "toAccount", "KHQR-0001",
                "amount", 1.00, "reference", "IT-V5"));
    }

    private void assertBadRequest(Map<String, Object> body) {
        ResponseEntity<String> response =
                rest.postForEntity("/api/v1/transfers", body, String.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    private long historyCount(String accountNumber, String reference) {
        TransactionView view = rest.getForObject(
                "/api/v1/accounts/" + accountNumber + "/transactions", TransactionView.class);
        assertThat(view).isNotNull();
        return view.transactions().stream()
                .filter(transaction -> reference.equals(transaction.reference()))
                .count();
    }

    private BigDecimal balance(String accountNumber) {
        BalanceView view = rest.getForObject("/api/v1/accounts/" + accountNumber + "/balance", BalanceView.class);
        assertThat(view).isNotNull();
        return view.balance();
    }

    private TransactionItem item(String accountNumber, String reference) {
        TransactionView view = rest.getForObject(
                "/api/v1/accounts/" + accountNumber + "/transactions", TransactionView.class);
        assertThat(view).isNotNull();
        assertThat(view.transactions()).isNotEmpty();
        return view.transactions().stream()
                .filter(transaction -> reference.equals(transaction.reference()))
                .findFirst()
                .orElseThrow(() -> new AssertionError(
                        "reference " + reference + " missing from history of " + accountNumber));
    }
}
