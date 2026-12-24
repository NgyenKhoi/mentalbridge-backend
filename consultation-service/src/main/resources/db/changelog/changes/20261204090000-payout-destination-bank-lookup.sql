--liquibase formatted sql

--changeset mentalbridge:consultation-20261204090000-payout-destination-bank-lookup
-- A PAYOS bank revision is VERIFIED either by an ADMIN holder check (confirmed_by) or by a bank lookup whose
-- holder equals the specialist's profile name (verified_by_bank_lookup); never pending with either set.
alter table specialist_payout_destination
    add column verified_by_bank_lookup boolean not null default false,
    drop constraint ck_specialist_payout_destination_verification,
    add constraint ck_specialist_payout_destination_verification check (
        (status <> 'VERIFIED' or verified_at is not null)
        and (status <> 'PENDING_CONFIRMATION'
            or (verified_at is null and confirmed_by is null and not verified_by_bank_lookup))
        and (payout_provider <> 'PAYOS' or status <> 'VERIFIED' or confirmed_by is not null or verified_by_bank_lookup)
    );
