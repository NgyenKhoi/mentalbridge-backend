--liquibase formatted sql

--changeset mentalbridge:identity-012-federated-identity runInTransaction:true
ALTER TABLE account ALTER COLUMN password_hash DROP NOT NULL;

CREATE TABLE federated_identity (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    account_id uuid NOT NULL REFERENCES account(id) ON DELETE CASCADE,
    provider varchar(32) NOT NULL,
    subject varchar(255) NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT ux_federated_identity_subject UNIQUE (provider, subject),
    CONSTRAINT ux_federated_identity_account_provider UNIQUE (account_id, provider),
    CONSTRAINT ck_federated_identity_provider CHECK (provider IN ('GOOGLE'))
);
