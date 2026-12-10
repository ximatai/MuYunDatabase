update upgrade_customer
set tier = case when legacy_status = 'VIP' then 'gold' else 'standard' end
where tier is null;
