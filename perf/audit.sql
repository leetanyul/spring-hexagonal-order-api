with audit as (
  select p.id, p.stock,
         count(distinct o.id) as orders,
         count(distinct o.request_key) as requests,
         count(*) filter (where o.state='PAID' and o.quantity=1 and o.amount=12345) as paid,
         count(t.id) as entries,
         count(distinct t.order_id) filter (
           where t.operation='CHARGE' and t.outcome='SUCCESS' and t.amount=12345
         ) as charges
    from products p
    left join orders o on p.id=o.product_id
    left join payments t on t.order_id=o.id
   where p.id=:'product_id'::uuid and p.name='load-fixture'
   group by p.id
)
select *, stock=0 and orders=100 and requests=100 and paid=100 and entries=100 and charges=100 as valid
from audit;
