-- 결제가 승인되지 않아 PENDING으로 되돌린 시각. 자동 만료가 이 시각부터 결제 시간을 다시 셈
ALTER TABLE reservation ADD COLUMN payment_reverted_at DATETIME(6) NULL;
