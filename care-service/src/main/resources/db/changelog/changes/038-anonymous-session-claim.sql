--liquibase formatted sql

--changeset mentalbridge:care-039-anonymous-session-claim runInTransaction:true
ALTER TABLE anonymous_assessment_session
    ADD COLUMN claimed_by_user_id uuid,
    ADD COLUMN claimed_at timestamptz,
    ADD COLUMN claimed_screening_episode_id uuid,
    ADD CONSTRAINT ck_anonymous_assessment_session_claim CHECK (
        (claimed_by_user_id IS NULL AND claimed_at IS NULL AND claimed_screening_episode_id IS NULL)
        OR (claimed_by_user_id IS NOT NULL AND claimed_at IS NOT NULL
            AND claimed_screening_episode_id IS NOT NULL AND closed_at IS NOT NULL)
    );
