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
select * from orders where state in ('PAYING','REFUNDING')
and updated_at<now()-interval '5 seconds' order by updated_at limit 100;
explain (analyze, buffers)
select outcome from payments where order_id=:'order_id'::uuid and operation='CHARGE';
