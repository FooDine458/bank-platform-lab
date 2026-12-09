package com.bankplatform.payments.account;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;

@RestController
public class AccountController {

    private final AccountRepository accountRepository;

    public AccountController(AccountRepository accountRepository) {
        this.accountRepository = accountRepository;
    }

    @GetMapping("/api/v1/accounts/{accountNumber}/balance")
    public ResponseEntity<BalanceResponse> balance(@PathVariable String accountNumber) {
        Account account = accountRepository.findByAccountNumberForUpdate(accountNumber)
                .orElseThrow(() -> new AccountNotFoundException(accountNumber));
        return ResponseEntity.ok(new BalanceResponse(account.getAccountNumber(), account.getBalance()));
    }

    @GetMapping("/api/v1/accounts/{accountNumber}/transactions")
    public ResponseEntity<TransactionView> transactions(@PathVariable String accountNumber) {
        Account account = accountRepository.findByAccountNumberForUpdate(accountNumber)
                .orElseThrow(() -> new AccountNotFoundException(accountNumber));
        return ResponseEntity.ok(new TransactionView(account.getAccountNumber(), account.getBalance()));
    }

    public record TransactionView(String accountNumber, BigDecimal balance) {}
}
