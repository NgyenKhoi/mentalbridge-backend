-- Up Migration

-- HCM cơ sở 4 was skipped in 14 (LOW confidence). Goong Places (2026-12-18) lists
-- "Bệnh Viện Tâm Thần TP.HCM - Cơ sở 4" at this point, about 650 m from the Phú Chánh centroid.
-- Same rule as 14: only fills a missing pair, and a changed row needs a new ADMIN review.
UPDATE safety_directory_entry
SET latitude = 11.06286,
    longitude = 106.70773,
    active = false,
    reviewed_by = NULL,
    reviewed_at = NULL,
    verified_by = NULL,
    verified_at = NULL,
    record_version = record_version + 1,
    updated_at = now()
WHERE seed_key = 'safety-directory-vn-20261217-79-bvtt-hcm-co-so-4'
  AND latitude IS NULL
  AND longitude IS NULL;
