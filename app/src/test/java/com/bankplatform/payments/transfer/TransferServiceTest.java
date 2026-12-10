package com.bankplatform.payments.transfer;

import com.bankplatform.payments.account.Account;
import com.bankplatform.payments.account.AccountNotFoundException;
import com.bankplatform.payments.account.AccountRepository;
import com.bankplatform.payments.transaction.Transaction;
import com.bankplatform.payments.transaction.TransactionRepository;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class TransferServiceTest {

    @Mock
    private AccountRepository accountRepository;

    @Mock
    private TransactionRepository transactionRepository;

    @Mock
    private EntityManager entityManager;

    @InjectMocks
    private TransferService transferService;

    private Account sokha;
    private Account dara;

    @BeforeEach
    void setUp() {
        sokha = new Account("KHQR-0001", "Sokha", new BigDecimal("500.00"), "USD");
        dara = new Account("KHQR-0002", "Dara", new BigDecimal("250.00"), "USD");
    }

    @Test
    void transferMovesMoneyAndRecordsTransaction() {
        when(accountRepository.findByAccountNumberForUpdate("KHQR-0001")).thenReturn(Optional.of(sokha));
        when(accountRepository.findByAccountNumberForUpdate("KHQR-0002")).thenReturn(Optional.of(dara));

        TransferResponse response = transferService.transfer(
                new TransferRequest("KHQR-0001", "KHQR-0002", new BigDecimal("100.00"), "LAB-001"));

        assertThat(sokha.getBalance()).isEqualByComparingTo("400.00");
        assertThat(dara.getBalance()).isEqualByComparingTo("350.00");
        assertThat(response.status()).isEqualTo("COMPLETED");
        assertThat(response.reference()).isEqualTo("LAB-001");
        // why: persist(), not save() — see the comment in TransferService. An
        // insert is what makes the primary key reject a racing duplicate.
        verify(entityManager).persist(any(Transaction.class));
    }

    @Test
    void transferRejectsDuplicateReferenceBeforeMovingMoney() {
        // why: unit-level twin of the double-spend regression test. The check
        // runs before any lock or balance change, so a retried reference costs
        // nothing.
        when(transactionRepository.existsById("LAB-006")).thenReturn(true);

        assertThatThrownBy(() -> transferService.transfer(
                new TransferRequest("KHQR-0001", "KHQR-0002", new BigDecimal("100.00"), "LAB-006")))
                .isInstanceOf(DuplicateReferenceException.class)
                .hasMessageContaining("LAB-006");

        assertThat(sokha.getBalance()).isEqualByComparingTo("500.00");
        assertThat(dara.getBalance()).isEqualByComparingTo("250.00");
        verifyNoInteractions(accountRepository, entityManager);
    }

    @Test
    void transferRejectsInsufficientFunds() {
        when(accountRepository.findByAccountNumberForUpdate("KHQR-0001")).thenReturn(Optional.of(sokha));
        when(accountRepository.findByAccountNumberForUpdate("KHQR-0002")).thenReturn(Optional.of(dara));

        assertThatThrownBy(() -> transferService.transfer(
                new TransferRequest("KHQR-0001", "KHQR-0002", new BigDecimal("900.00"), "LAB-002")))
                .isInstanceOf(InsufficientFundsException.class)
                .hasMessageContaining("KHQR-0001");

        assertThat(sokha.getBalance()).isEqualByComparingTo("500.00");
        assertThat(dara.getBalance()).isEqualByComparingTo("250.00");
        verify(entityManager, never()).persist(any(Transaction.class));
    }

    @Test
    void transferRejectsSameAccount() {
        assertThatThrownBy(() -> transferService.transfer(
                new TransferRequest("KHQR-0001", "KHQR-0001", new BigDecimal("10.00"), "LAB-003")))
                .isInstanceOf(TransferValidationException.class)
                .hasMessageContaining("differ");

        verifyNoInteractions(accountRepository, transactionRepository);
    }

    @Test
    void transferRejectsNegativeAmount() {
        assertThatThrownBy(() -> transferService.transfer(
                new TransferRequest("KHQR-0001", "KHQR-0002", new BigDecimal("-10.00"), "LAB-004")))
                .isInstanceOf(TransferValidationException.class)
                .hasMessageContaining("greater than zero");

        verifyNoInteractions(accountRepository, transactionRepository);
    }

    @Test
    void transferRejectsUnknownAccount() {
        // why: the service locks the lower account number first, so KHQR-0002 is
        // looked up before the missing KHQR-9999
        when(accountRepository.findByAccountNumberForUpdate("KHQR-0002")).thenReturn(Optional.of(dara));
        when(accountRepository.findByAccountNumberForUpdate("KHQR-9999")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> transferService.transfer(
                new TransferRequest("KHQR-9999", "KHQR-0002", new BigDecimal("10.00"), "LAB-005")))
                .isInstanceOf(AccountNotFoundException.class)
                .hasMessageContaining("KHQR-9999");
    }
}
