CREATE TABLE IF NOT EXISTS account (
    account_number VARCHAR(50) PRIMARY KEY,
    account_name VARCHAR(100) NOT NULL,
    balance NUMERIC(19,2) NOT NULL DEFAULT 0.00,
    currency VARCHAR(3) NOT NULL DEFAULT 'USD',
    version BIGINT DEFAULT 0
);

CREATE TABLE IF NOT EXISTS transaction (
    reference VARCHAR(100) PRIMARY KEY,
    from_account VARCHAR(50) NOT NULL,
    to_account VARCHAR(50) NOT NULL,
    amount NUMERIC(19,2) NOT NULL,
    currency VARCHAR(3) NOT NULL,
    status VARCHAR(20) NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

ALTER TABLE IF EXISTS transaction
    ADD CONSTRAINT fk_transaction_from_account
    FOREIGN KEY (from_account) REFERENCES account(account_number);

ALTER TABLE IF EXISTS transaction
    ADD CONSTRAINT fk_transaction_to_account
    FOREIGN KEY (to_account) REFERENCES account(account_number);
