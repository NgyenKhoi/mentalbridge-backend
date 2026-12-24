--liquibase formatted sql

--changeset mentalbridge:consultation-20261207090000-partial-specialist-payout
alter table specialist_payout drop constraint uq_specialist_payout_day;
alter table specialist_payout add column requested_amount_minor bigint,
    add constraint ck_specialist_payout_requested_amount check (
        requested_amount_minor is null or (requested_amount_minor > 0 and requested_amount_minor = amount_minor)
    );
drop index uq_specialist_payout_item_active_earning;
create index ix_specialist_payout_item_active_earning
    on specialist_payout_item (earning_id) where released_at is null;
