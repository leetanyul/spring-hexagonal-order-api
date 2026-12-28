create table users (
  id uuid primary key,
  email varchar(254) not null unique check (email = lower(email)),
  password_hash varchar(255) not null,
  role varchar(16) not null check (role in ('USER', 'ADMIN')),
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now()
);

create table products (
  id uuid primary key,
  name varchar(100) not null check (btrim(name) <> ''),
  unit_price bigint not null check (unit_price between 1 and 1000000000),
  stock integer not null check (stock between 0 and 1000000000),
  version bigint not null default 0,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now()
);

create table orders (
  id uuid primary key,
  user_id uuid not null references users,
  product_id uuid not null references products,
  quantity integer not null check (quantity between 1 and 1000),
  amount bigint not null check (amount between 1 and 1000000000000),
  request_key uuid not null,
  auto_pay boolean not null,
  scenario varchar(32) not null check (scenario in ('SUCCESS','DECLINE','SLOW','RETRY_ONCE','TIMEOUT_AFTER_COMMIT')),
  state varchar(16) not null check (state in ('RESERVED','PAYING','PAID','CANCELLED','DECLINED','REFUNDING','REFUNDED')),
  created_at timestamptz not null,
  updated_at timestamptz not null default now(),
  unique (user_id, request_key)
);
create index orders_history on orders(user_id, created_at desc, id desc);
create index orders_product on orders(product_id);
create index orders_pending on orders(updated_at) where state in ('PAYING','REFUNDING');

-- 모의 PG 원장. 외부 승인 성공과 주문 반영 사이의 실패를 재현하므로 별도 커밋한다.
create table payments (
  id uuid primary key,
  order_id uuid not null references orders,
  operation varchar(16) not null check (operation in ('CHARGE','REFUND')),
  outcome varchar(16) not null check (outcome in ('SUCCESS','DECLINED')),
  amount bigint not null check (amount > 0),
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  unique(order_id, operation)
);
