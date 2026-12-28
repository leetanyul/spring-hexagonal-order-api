-- 테스트 전용 DB에서 부하 실험 후 실행한다.
analyze orders;
analyze products;
analyze payments;

explain (analyze, buffers)
select * from orders where user_id=:'user_id'::uuid
order by created_at desc,id desc limit 50;
explain (analyze, buffers)
select * from orders where user_id=:'user_id'::uuid and request_key=:'request_key'::uuid;
explain (analyze, buffers)
select id from (
  (select id,next_recovery_at from orders where state in ('PAYING','REFUNDING')
    and next_recovery_at<=statement_timestamp() order by next_recovery_at,id limit 80)
  union
  (select id,next_recovery_at from orders where state in ('PAYING','REFUNDING')
    and next_recovery_at<=statement_timestamp() order by next_recovery_at desc,id desc limit 20)
) candidates order by next_recovery_at,id;
explain (analyze, buffers)
select id from orders where state='RESERVED' and expires_at<=statement_timestamp()
order by expires_at,id limit 100;
explain (analyze, buffers)
select * from orders where state in ('PAYMENT_REVIEW','REFUND_REVIEW') order by updated_at,id limit 50;
explain (analyze, buffers)
select outcome from payments where order_id=:'order_id'::uuid and operation='CHARGE';
