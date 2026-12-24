-- Up Migration

UPDATE safety_directory_entry AS entry
SET latitude = seed.latitude,
    longitude = seed.longitude,
    active = false,
    reviewed_by = NULL,
    reviewed_at = NULL,
    verified_by = NULL,
    verified_at = NULL,
    record_version = entry.record_version + 1,
    updated_at = now()
FROM (VALUES
  ('safety-directory-vn-20261217-01-bach-mai-nimh', 21.00340, 105.83871),
  ('safety-directory-vn-20261217-01-bvtt-tw1', 20.86965, 105.84375),
  ('safety-directory-vn-20261217-01-bvtt-ha-noi', 21.03500, 105.90955),
  ('safety-directory-vn-20261217-01-mai-huong', 20.99877, 105.85130),
  ('safety-directory-vn-20261217-01-nhi-tw-tam-than', 21.02454, 105.80813),
  ('safety-directory-vn-20261217-48-bvtt-da-nang', 16.07955, 108.14604),
  ('safety-directory-vn-20261217-48-bvtt-quang-nam', 15.59920, 108.48008),
  ('safety-directory-vn-20261217-79-bvtt-hcm-co-so-1', 10.75246, 106.67829),
  ('safety-directory-vn-20261217-79-bvtt-hcm-co-so-3', 10.80100, 106.68262),
  ('safety-directory-vn-20261217-79-nhi-dong-1-tam-ly', 10.76889, 106.67042)
) AS seed(seed_key, latitude, longitude)
WHERE entry.seed_key = seed.seed_key
  AND entry.latitude IS NULL
  AND entry.longitude IS NULL;
