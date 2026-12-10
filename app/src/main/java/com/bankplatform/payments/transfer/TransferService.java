package com.bankplatform.payments.transfer;

import com.bankplatform.payments.account.Account;
import com.bankplatform.payments.account.AccountNotFoundException;
import com.bankplatform.payments.account.AccountRepository;
import com.bankplatform.payments.transaction.Transaction;
import com.bankplatform.payments.transaction.TransactionRepository;
import jakarta.persistence.EntityManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.Objects;

@Service
public class TransferService {

    private final AccountRepository accountRepository;
    private final TransactionRepository transactionRepository;
    // why: constructor injection, not a @PersistenceContext field — the service
    // is unit-tested by constructing it directly, and a field injected only by
    // Spring would be null there (the first run of TransferServiceTest failed
    // with exactly that NPE). Spring injects a shared EntityManager proxy.
    private final EntityManager entityManager;

    public TransferService(AccountRepository accountRepository,
                           TransactionRepository transactionRepository,
                           EntityManager entityManager) {
        this.accountRepository = accountRepository;
        this.transactionRepository = transactionRepository;
        this.entityManager = entityManager;
    }

    @Transactional
    public TransferResponse transfer(TransferRequest request) {
        validate(request);

        // why: the reference is the primary key of the audit table, so reusing
        // one must fail before a single balance changes. Without this check a
        // repeated reference debited the account twice while save() merged the
        // existing audit row instead of inserting a new one — money left and the
        // history still showed one row.
        if (transactionRepository.existsById(request.reference())) {
            throw new DuplicateReferenceException(request.reference());
        }

        // why: lock in a stable order (by account number) so two opposite
        // transfers cannot deadlock each other in PostgreSQL
        Account first;
        Account second;
        if (request.fromAccount().compareTo(request.toAccount()) < 0) {
            first = lock(request.fromAccount());
            second = lock(request.toAccount());
        } else {
            first = lock(request.toAccount());
            second = lock(request.fromAccount());
        }

        Account from = first.getAccountNumber().equals(request.fromAccount()) ? first : second;
        Account to = first.getAccountNumber().equals(request.toAccount()) ? first : second;

        if (from.getBalance().compareTo(request.amount()) < 0) {
            throw new InsufficientFundsException(from.getAccountNumber());
        }

        from.debit(request.amount());
        to.credit(request.amount());

        // why: the debit and credit are dirty-checked by JPA, so only the audit
        // record needs an explicit write inside the same transaction. persist()
        // rather than save(): the id is pre-assigned and Transaction has no
        // @Version, so Spring Data's save() decides the row already exists and
        // issues a merge — an UPDATE that cannot violate the primary key. An
        // INSERT lets the database reject the racing duplicate, which rolls the
        // whole transfer back instead of moving money twice.
        Transaction transaction = new Transaction(
                request.reference(),
                from.getAccountNumber(),
                to.getAccountNumber(),
                request.amount(),
                from.getCurrency(),
                "COMPLETED");
        entityManager.persist(transaction);

        return TransferResponse.from(transaction);
    }

    private Account lock(String accountNumber) {
        return accountRepository.findByAccountNumberForUpdate(accountNumber)
                .orElseThrow(() -> new AccountNotFoundException(accountNumber));
    }

    private void validate(TransferRequest request) {
        if (request == null) {
            throw new TransferValidationException("Transfer request is required");
        }
        if (request.fromAccount() == null || request.fromAccount().isBlank()
                || request.toAccount() == null || request.toAccount().isBlank()) {
            throw new TransferValidationException("Both account numbers are required");
        }
        if (request.reference() == null || request.reference().isBlank()) {
            throw new TransferValidationException("A reference is required");
        }
        if (request.amount() == null) {
            throw new TransferValidationException("An amount is required");
        }
        // why: compareTo, not equals, because 0.00 and 0 have different scales
        if (request.amount().compareTo(BigDecimal.ZERO) <= 0) {
            throw new TransferValidationException("Amount must be greater than zero");
        }
        if (Objects.equals(request.fromAccount(), request.toAccount())) {
            throw new TransferValidationException("Source and destination must differ");
        }
    }
}
