--liquibase formatted sql

--changeset mentalbridge:consultation-20261231100000-upgrade-credit-ledger-events
alter table service_credit_ledger
    drop constraint ck_service_credit_ledger_event,
    drop constraint ck_service_credit_ledger_appointment,
    add constraint ck_service_credit_ledger_event check (
        event_type in ('PROVISIONED', 'HELD', 'CONSUMED', 'RELEASED', 'FORFEITED', 'ADJUSTED_RELEASED', 'REVOKED',
            'UPGRADE_HELD', 'UPGRADE_RELEASED', 'UPGRADE_REVOKED')
    ),
    add constraint ck_service_credit_ledger_appointment check (
        (event_type in ('PROVISIONED', 'UPGRADE_HELD', 'UPGRADE_RELEASED', 'UPGRADE_REVOKED') and appointment_id is null)
        or event_type = 'REVOKED'
        or (event_type in ('HELD', 'CONSUMED', 'RELEASED', 'FORFEITED', 'ADJUSTED_RELEASED')
            and appointment_id is not null)
    );
