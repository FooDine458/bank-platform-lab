INSERT INTO account (account_number, account_name, balance, currency) VALUES
    ('KHQR-0001', 'Sokha', 500.00, 'USD'),
    ('KHQR-0002', 'Dara', 250.00, 'USD')
ON CONFLICT (account_number) DO NOTHING;
