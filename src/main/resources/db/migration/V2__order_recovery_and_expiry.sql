alter table orders
  drop constraint orders_state_check,
  add column expires_at timestamptz,
  add column recovery_attempts integer not null default 0,
  add column next_recovery_at timestamptz,
  add column recovery_token uuid;

update orders set expires_at = now() + interval '30 minutes' where state = 'RESERVED';
update orders set next_recovery_at = now() where state in ('PAYING','REFUNDING');

alter table orders
  add constraint orders_state_check check (state in (
    'RESERVED','PAYING','PAID','CANCELLED','DECLINED','REFUNDING','REFUNDED',
    'EXPIRED','REFUND_DECLINED','PAYMENT_REVIEW','REFUND_REVIEW')),
  add constraint orders_expiry_check check ((state = 'RESERVED') = (expires_at is not null)),
  add constraint orders_recovery_check check (
    recovery_attempts between 0 and 5 and
    (state in ('PAYING','REFUNDING')) = (next_recovery_at is not null) and
    (recovery_token is null or (next_recovery_at is not null and recovery_attempts > 0))
  );

drop index orders_pending;
create index orders_due on orders(next_recovery_at, id) where state in ('PAYING','REFUNDING');
create index orders_expiry on orders(expires_at, id) where state = 'RESERVED';
create index orders_review on orders(updated_at, id) where state in ('PAYMENT_REVIEW','REFUND_REVIEW');
