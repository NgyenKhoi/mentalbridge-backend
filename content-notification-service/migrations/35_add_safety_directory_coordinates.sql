-- Up Migration

ALTER TABLE safety_directory_entry
  ADD COLUMN latitude numeric(8,5),
  ADD COLUMN longitude numeric(8,5),
  ADD CONSTRAINT ck_safety_directory_location_pair CHECK (
    (latitude IS NULL) = (longitude IS NULL)
  ),
  ADD CONSTRAINT ck_safety_directory_latitude CHECK (latitude BETWEEN -90 AND 90),
  ADD CONSTRAINT ck_safety_directory_longitude CHECK (longitude BETWEEN -180 AND 180);
