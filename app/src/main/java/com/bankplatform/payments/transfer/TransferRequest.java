package com.bankplatform.payments.transfer;

public record TransferRequest(String fromAccount, String toAccount,
                              java.math.BigDecimal amount, String reference) {}
