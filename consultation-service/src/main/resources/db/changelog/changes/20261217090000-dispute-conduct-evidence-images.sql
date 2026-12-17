--liquibase formatted sql

--changeset mentalbridge:consultation-20261217090000-dispute-conduct-evidence-images
alter table appointment_dispute
    drop constraint ck_appointment_dispute_reason,
    add constraint ck_appointment_dispute_reason check (reason_code in (
        'OUTCOME_INCORRECT', 'PARTICIPATION_EVIDENCE_INCORRECT',
        'SESSION_DELIVERY_NOT_RECOGNIZED', 'TECHNICAL_FAILURE', 'SPECIALIST_CONDUCT'
    )),
    add constraint ck_appointment_dispute_conduct_role check (
        reason_code <> 'SPECIALIST_CONDUCT' or opened_by_role = 'USER'
    );

create table appointment_dispute_evidence_image (
    id uuid primary key,
    dispute_id uuid not null references appointment_dispute(id),
    uploaded_by_account_id uuid not null,
    media_type varchar(16) not null,
    file_bytes bigint not null,
    content_sha256 char(64) not null,
    storage_key varchar(255) not null,
    storage_format varchar(8) not null,
    idempotency_key varchar(128) not null,
    created_at timestamptz not null,
    constraint uq_dispute_evidence_image_storage unique (storage_key),
    constraint uq_dispute_evidence_image_command unique (uploaded_by_account_id, idempotency_key),
    constraint ck_dispute_evidence_image_media check (media_type in ('image/jpeg', 'image/png', 'image/webp')),
    constraint ck_dispute_evidence_image_bytes check (file_bytes between 1 and 5242880),
    constraint ck_dispute_evidence_image_key check (char_length(idempotency_key) between 16 and 128)
);

create index ix_dispute_evidence_image_dispute
    on appointment_dispute_evidence_image (dispute_id, created_at, id);
