package com.bankplatform.payments.account;

public record BalanceResponse(String accountNumber, java.math.BigDecimal balance) {}
