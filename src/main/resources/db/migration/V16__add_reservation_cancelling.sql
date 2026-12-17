-- 환불 요청 중(CANCELLING)인 예약의 시작 시각과 환불 금액. 환불 결과를 모른 채 끝났을 때(타임아웃, 서버 재시작) 같은 금액으로 이어서 처리하는 데 씀
ALTER TABLE reservation ADD COLUMN cancelling_started_at DATETIME(6) NULL;
ALTER TABLE reservation ADD COLUMN cancelling_refund_amount INT NULL;
