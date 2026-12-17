-- Up Migration
-- Initial real safety-directory inventory for Hà Nội (01), Đà Nẵng (48) and
-- TP. Hồ Chí Minh (79), prepared 2026-12-17 from official or clearly
-- authoritative public sources (one source URL per row; evidence table in the
-- story handoff). Policy: MB-VN-SAFETY-DIRECTORY-001 "Seed process".
--
-- Importing never grants review or active status: every row is seeded
-- inactive with no reviewer/verifier. An ADMIN activates each row only after
-- re-checking it against its source, through
-- POST /api/v1/safety-directory/admin/entries/{id}/review?version=0,
-- which records the accountable reviewer and starts the 90-day freshness window.
-- Phones are stored exactly as the source publishes them.
-- The controlled demo row (controlled-demo-safety-directory-v1) is unchanged.

CREATE TEMP TABLE seed_safety_directory_inventory_20261217 ON COMMIT DROP AS
SELECT *
FROM (VALUES
  -- Hà Nội (01)
  ('00000000-0000-4000-8000-000000000711'::uuid, 'safety-directory-vn-20261217-01-bach-mai-nimh',
   'Viện Sức khỏe Tâm thần – Bệnh viện Bạch Mai', '024.35765344',
   'Tòa T4, T5, T6, Bệnh viện Bạch Mai, 78 Giải Phóng, phường Kim Liên, Hà Nội',
   'Bệnh viện Bạch Mai',
   'https://bachmai.gov.vn/en/department/vien-suc-khoe-tam-than/b512eb57-1918-9f43-f356-1773ba4f6d1c',
   '01', 'Hà Nội'),
  ('00000000-0000-4000-8000-000000000712'::uuid, 'safety-directory-vn-20261217-01-bvtt-tw1',
   'Bệnh viện Tâm thần Trung ương 1', '024.33.853.227',
   'Xã Thường Tín, Hà Nội',
   'Bệnh viện Tâm thần Trung ương 1',
   'https://bvtttw1.gov.vn/',
   '01', 'Hà Nội'),
  ('00000000-0000-4000-8000-000000000713'::uuid, 'safety-directory-vn-20261217-01-bvtt-ha-noi',
   'Bệnh viện Tâm thần Hà Nội', '0967301616',
   'Số 30, Ngõ 467, đường Nguyễn Văn Linh, phường Phúc Lợi, TP. Hà Nội',
   'Bệnh viện Tâm thần Hà Nội',
   'https://benhvientamthanhanoi.com/lien-he/',
   '01', 'Hà Nội'),
  ('00000000-0000-4000-8000-000000000714'::uuid, 'safety-directory-vn-20261217-01-mai-huong',
   'Bệnh viện Tâm thần ban ngày Mai Hương', '0243 - 627 - 5762',
   'Số 4, Phố Hồng Mai, Quận Hai Bà Trưng - Hà Nội',
   'Bệnh viện Tâm thần ban ngày Mai Hương',
   'https://maihuong.gov.vn/',
   '01', 'Hà Nội'),
  ('00000000-0000-4000-8000-000000000715'::uuid, 'safety-directory-vn-20261217-01-nhi-tw-tam-than',
   'Khoa Tâm thần – Bệnh viện Nhi Trung ương', '0246 273 8964',
   'Tầng 1 nhà V, 18/879 đường La Thành, phường Láng, TP. Hà Nội',
   'Bệnh viện Nhi Trung ương',
   'https://benhviennhitrunguong.gov.vn/kham-va-tu-van-chuyen-khoa-tam-than',
   '01', 'Hà Nội'),
  -- Đà Nẵng (48)
  ('00000000-0000-4000-8000-000000000716'::uuid, 'safety-directory-vn-20261217-48-bvtt-da-nang',
   'Bệnh viện Tâm thần thành phố Đà Nẵng', '0236.3 842 326',
   '193 Nguyễn Lương Bằng, phường Liên Chiểu, Đà Nẵng',
   'Sở Y tế thành phố Đà Nẵng',
   'https://hoavang.danang.gov.vn/vi/web/syt/w/benh-vien-tam-than-thanh-pho-da-nang-2929506',
   '48', 'Đà Nẵng'),
  ('00000000-0000-4000-8000-000000000717'::uuid, 'safety-directory-vn-20261217-48-bvtt-quang-nam',
   'Bệnh viện Tâm thần Quảng Nam', '(0235).3.852.648',
   'Đường Nguyễn Văn Trỗi, phường Quảng Phú, TP Đà Nẵng',
   'Bệnh viện Tâm thần Quảng Nam',
   'https://benhvientamthanquangnam.gov.vn/',
   '48', 'Đà Nẵng'),
  -- TP. Hồ Chí Minh (79)
  ('00000000-0000-4000-8000-000000000718'::uuid, 'safety-directory-vn-20261217-79-bvtt-hcm-co-so-1',
   'Bệnh viện Tâm thần TP. Hồ Chí Minh – Cơ sở 1', '(028) 39234675',
   'Số 766 đường Võ Văn Kiệt, phường Chợ Quán, TP. Hồ Chí Minh',
   'Bệnh viện Tâm thần TP. Hồ Chí Minh',
   'https://bvtt-tphcm.org.vn/lien-he/',
   '79', 'Hồ Chí Minh'),
  ('00000000-0000-4000-8000-000000000719'::uuid, 'safety-directory-vn-20261217-79-bvtt-hcm-co-so-3',
   'Bệnh viện Tâm thần TP. Hồ Chí Minh – Cơ sở 3', '1900.1267',
   '165B Phan Đăng Lưu, phường Cầu Kiệu, TP. Hồ Chí Minh',
   'Bệnh viện Tâm thần TP. Hồ Chí Minh',
   'https://bvtt-tphcm.org.vn/lien-he/',
   '79', 'Hồ Chí Minh'),
  ('00000000-0000-4000-8000-00000000071a'::uuid, 'safety-directory-vn-20261217-79-bvtt-hcm-co-so-4',
   'Bệnh viện Tâm thần TP. Hồ Chí Minh – Cơ sở 4', '1900.1267',
   'Khu phố Phú Chánh, phường Bình Dương, TP. Hồ Chí Minh',
   'VOH (Đài Tiếng nói Nhân dân TP. Hồ Chí Minh)',
   'https://voh.com.vn/suc-khoe/benh-vien-tam-than-tp-ho-chi-minh-co-so-4-chinh-thuc-di-vao-hoat-dong-658866.html',
   '79', 'Hồ Chí Minh'),
  ('00000000-0000-4000-8000-00000000071b'::uuid, 'safety-directory-vn-20261217-79-nhi-dong-1-tam-ly',
   'Khoa Tâm lý – Bệnh viện Nhi Đồng 1', '19002115',
   '341 Sư Vạn Hạnh, phường Vườn Lài, TP. Hồ Chí Minh',
   'Bệnh viện Nhi Đồng 1',
   'https://nhidong.org.vn/khoa-tam-ly-cctc47.aspx',
   '79', 'Hồ Chí Minh')
) AS seed (id, seed_key, name, phone, address, source_name, source_reference,
           province_code, province_name);

INSERT INTO safety_directory_entry (
  id, name, entry_type, phone, address, active, source_name, source_reference,
  source_retrieved_at, reviewed_by, reviewed_at, verified_by, verified_at, seed_key
)
SELECT id, name, 'FACILITY', phone, address, false, source_name, source_reference,
       '2026-12-17T04:00:00+07:00'::timestamptz, NULL, NULL, NULL, NULL, seed_key
FROM seed_safety_directory_inventory_20261217
ON CONFLICT (seed_key) DO NOTHING;

INSERT INTO safety_directory_coverage (
  entry_id, ordinal, coverage_level, province_code, province_name, district_code, district_name
)
SELECT id, 0, 'PROVINCE', province_code, province_name, NULL, NULL
FROM seed_safety_directory_inventory_20261217
ON CONFLICT (entry_id, ordinal) DO NOTHING;

-- Reject drift of an already applied seed key. Activation by an ADMIN
-- (active, review fields, record_version) is expected and not drift.
DO $$
DECLARE
  v_missing int;
BEGIN
  SELECT count(*) INTO v_missing
  FROM seed_safety_directory_inventory_20261217 s
  WHERE NOT EXISTS (
    SELECT 1
    FROM safety_directory_entry e
    WHERE e.seed_key = s.seed_key
      AND e.id = s.id
      AND e.name = s.name
      AND e.entry_type = 'FACILITY'
      AND e.phone = s.phone
      AND e.address = s.address
      AND e.source_name = s.source_name
      AND e.source_reference = s.source_reference
      AND e.source_retrieved_at = '2026-12-17T04:00:00+07:00'::timestamptz
  )
  OR (SELECT count(*) FROM safety_directory_coverage c WHERE c.entry_id = s.id) <> 1
  OR NOT EXISTS (
    SELECT 1
    FROM safety_directory_coverage c
    WHERE c.entry_id = s.id
      AND c.ordinal = 0
      AND c.coverage_level = 'PROVINCE'
      AND c.province_code = s.province_code
      AND c.province_name = s.province_name
      AND c.district_code IS NULL
      AND c.district_name IS NULL
  );

  IF v_missing <> 0 THEN
    RAISE EXCEPTION
      'safety directory inventory 2026-12-17 differs from the reviewed release (% rows)', v_missing;
  END IF;
END $$;
