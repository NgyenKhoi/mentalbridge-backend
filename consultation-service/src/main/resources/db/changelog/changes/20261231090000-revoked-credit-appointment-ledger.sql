--liquibase formatted sql

--changeset mentalbridge:consultation-20261231090000-revoked-credit-appointment-ledger
alter table service_credit_ledger
    drop constraint ck_service_credit_ledger_appointment,
    add constraint ck_service_credit_ledger_appointment check (
        (event_type = 'PROVISIONED' and appointment_id is null)
        or event_type = 'REVOKED'
        or (event_type not in ('PROVISIONED', 'REVOKED') and appointment_id is not null)
    );
