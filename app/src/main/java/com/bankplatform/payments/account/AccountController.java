package com.bankplatform.payments.account;

import com.bankplatform.payments.transaction.Transaction;
import com.bankplatform.payments.transaction.TransactionRepository;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

@RestController
public class AccountController {

    private final AccountRepository accountRepository;
    private final TransactionRepository transactionRepository;

    public AccountController(AccountRepository accountRepository,
                             TransactionRepository transactionRepository) {
        this.accountRepository = accountRepository;
        this.transactionRepository = transactionRepository;
    }

    @GetMapping("/api/v1/accounts/{accountNumber}/balance")
    public ResponseEntity<BalanceResponse> balance(@PathVariable String accountNumber) {
        // why: a read must use the plain lookup, never findByAccountNumberForUpdate.
        // That method carries @Lock(PESSIMISTIC_WRITE), and with open-in-view
        // disabled there is no transaction to hold the lock in — the query failed
        // with "Query requires transaction be in progress" and every balance read
        // returned 500. Even with a transaction it would be wrong: a balance read
        // would queue behind every transfer on the same row. The lock belongs to
        // the transfer path, where money is actually moved.
        Account account = findAccount(accountNumber);
        return ResponseEntity.ok(new BalanceResponse(account.getAccountNumber(), account.getBalance()));
    }

    @GetMapping("/api/v1/accounts/{accountNumber}/transactions")
    public ResponseEntity<TransactionView> transactions(@PathVariable String accountNumber) {
        // why: same unlocked read as the balance endpoint, plus the audit rows for
        // this account. Both directions matter — money leaving and money arriving.
        Account account = findAccount(accountNumber);
        List<TransactionItem> history = transactionRepository.findHistory(accountNumber).stream()
                .map(transaction -> toItem(accountNumber, transaction))
                .toList();
        return ResponseEntity.ok(
                new TransactionView(account.getAccountNumber(), account.getBalance(), history));
    }

    private Account findAccount(String accountNumber) {
        return accountRepository.findById(accountNumber)
                .orElseThrow(() -> new AccountNotFoundException(accountNumber));
    }

    private static TransactionItem toItem(String accountNumber, Transaction transaction) {
        boolean outgoing = accountNumber.equals(transaction.getFromAccount());
        return new TransactionItem(
                transaction.getReference(),
                // why: the counterparty is whichever side this account is not.
                outgoing ? transaction.getToAccount() : transaction.getFromAccount(),
                outgoing ? "DEBIT" : "CREDIT",
                transaction.getAmount(),
                transaction.getCurrency(),
                transaction.getStatus(),
                transaction.getCreatedAt());
    }

    public record TransactionView(String accountNumber, BigDecimal balance, List<TransactionItem> transactions) {}

    public record TransactionItem(String reference,
                                  String counterparty,
                                  String direction,
                                  BigDecimal amount,
                                  String currency,
                                  String status,
                                  LocalDateTime occurredAt) {}
}
