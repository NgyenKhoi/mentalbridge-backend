-- Up Migration
-- Area names users type for Hà Nội (01), Đà Nẵng (48) and TP. Hồ Chí Minh (79):
-- the districts and towns in use before the 1 July 2025 two-tier reform, plus
-- the provinces merged into Đà Nẵng (Quảng Nam) and TP. Hồ Chí Minh (Bình
-- Dương, Bà Rịa - Vũng Tàu) with their main cities. Every alias resolves to its
-- province only (district_code NULL): directory coverage is province-level and
-- V1 has no proximity (policy MB-VN-SAFETY-DIRECTORY-001 "Area lookup").
-- Matching ignores case, diacritics and prefixes such as quận/huyện/phường, so
-- one accented row per name is enough.

INSERT INTO safety_directory_area_alias (alias_text, province_code, district_code, canonical, seed_key)
VALUES
  -- Đà Nẵng (48)
  ('Hải Châu', '48', NULL, false, 'area-alias-48-hai-chau'),
  ('Thanh Khê', '48', NULL, false, 'area-alias-48-thanh-khe'),
  ('Sơn Trà', '48', NULL, false, 'area-alias-48-son-tra'),
  ('Ngũ Hành Sơn', '48', NULL, false, 'area-alias-48-ngu-hanh-son'),
  ('Liên Chiểu', '48', NULL, false, 'area-alias-48-lien-chieu'),
  ('Cẩm Lệ', '48', NULL, false, 'area-alias-48-cam-le'),
  ('Hòa Vang', '48', NULL, false, 'area-alias-48-hoa-vang'),
  ('Hoàng Sa', '48', NULL, false, 'area-alias-48-hoang-sa'),
  ('Quảng Nam', '48', NULL, false, 'area-alias-48-quang-nam'),
  ('Tam Kỳ', '48', NULL, false, 'area-alias-48-tam-ky'),
  ('Hội An', '48', NULL, false, 'area-alias-48-hoi-an'),
  -- TP. Hồ Chí Minh (79)
  ('Quận 1', '79', NULL, false, 'area-alias-79-quan-1'),
  ('Quận 2', '79', NULL, false, 'area-alias-79-quan-2'),
  ('Quận 3', '79', NULL, false, 'area-alias-79-quan-3'),
  ('Quận 4', '79', NULL, false, 'area-alias-79-quan-4'),
  ('Quận 5', '79', NULL, false, 'area-alias-79-quan-5'),
  ('Quận 6', '79', NULL, false, 'area-alias-79-quan-6'),
  ('Quận 7', '79', NULL, false, 'area-alias-79-quan-7'),
  ('Quận 8', '79', NULL, false, 'area-alias-79-quan-8'),
  ('Quận 9', '79', NULL, false, 'area-alias-79-quan-9'),
  ('Quận 10', '79', NULL, false, 'area-alias-79-quan-10'),
  ('Quận 11', '79', NULL, false, 'area-alias-79-quan-11'),
  ('Quận 12', '79', NULL, false, 'area-alias-79-quan-12'),
  ('Bình Thạnh', '79', NULL, false, 'area-alias-79-binh-thanh'),
  ('Gò Vấp', '79', NULL, false, 'area-alias-79-go-vap'),
  ('Phú Nhuận', '79', NULL, false, 'area-alias-79-phu-nhuan'),
  ('Tân Bình', '79', NULL, false, 'area-alias-79-tan-binh'),
  ('Tân Phú', '79', NULL, false, 'area-alias-79-tan-phu'),
  ('Bình Tân', '79', NULL, false, 'area-alias-79-binh-tan'),
  ('Thủ Đức', '79', NULL, false, 'area-alias-79-thu-duc'),
  ('Bình Chánh', '79', NULL, false, 'area-alias-79-binh-chanh'),
  ('Hóc Môn', '79', NULL, false, 'area-alias-79-hoc-mon'),
  ('Củ Chi', '79', NULL, false, 'area-alias-79-cu-chi'),
  ('Nhà Bè', '79', NULL, false, 'area-alias-79-nha-be'),
  ('Cần Giờ', '79', NULL, false, 'area-alias-79-can-gio'),
  ('Bình Dương', '79', NULL, false, 'area-alias-79-binh-duong'),
  ('Thủ Dầu Một', '79', NULL, false, 'area-alias-79-thu-dau-mot'),
  ('Bà Rịa - Vũng Tàu', '79', NULL, false, 'area-alias-79-ba-ria-vung-tau'),
  ('Vũng Tàu', '79', NULL, false, 'area-alias-79-vung-tau'),
  -- Hà Nội (01)
  ('Ba Đình', '01', NULL, false, 'area-alias-01-ba-dinh'),
  ('Hoàn Kiếm', '01', NULL, false, 'area-alias-01-hoan-kiem'),
  ('Tây Hồ', '01', NULL, false, 'area-alias-01-tay-ho'),
  ('Long Biên', '01', NULL, false, 'area-alias-01-long-bien'),
  ('Cầu Giấy', '01', NULL, false, 'area-alias-01-cau-giay'),
  ('Đống Đa', '01', NULL, false, 'area-alias-01-dong-da'),
  ('Hai Bà Trưng', '01', NULL, false, 'area-alias-01-hai-ba-trung'),
  ('Hoàng Mai', '01', NULL, false, 'area-alias-01-hoang-mai'),
  ('Thanh Xuân', '01', NULL, false, 'area-alias-01-thanh-xuan'),
  ('Nam Từ Liêm', '01', NULL, false, 'area-alias-01-nam-tu-liem'),
  ('Bắc Từ Liêm', '01', NULL, false, 'area-alias-01-bac-tu-liem'),
  ('Từ Liêm', '01', NULL, false, 'area-alias-01-tu-liem'),
  ('Hà Đông', '01', NULL, false, 'area-alias-01-ha-dong'),
  ('Sơn Tây', '01', NULL, false, 'area-alias-01-son-tay'),
  ('Ba Vì', '01', NULL, false, 'area-alias-01-ba-vi'),
  ('Phúc Thọ', '01', NULL, false, 'area-alias-01-phuc-tho'),
  ('Đan Phượng', '01', NULL, false, 'area-alias-01-dan-phuong'),
  ('Hoài Đức', '01', NULL, false, 'area-alias-01-hoai-duc'),
  ('Quốc Oai', '01', NULL, false, 'area-alias-01-quoc-oai'),
  ('Thạch Thất', '01', NULL, false, 'area-alias-01-thach-that'),
  ('Chương Mỹ', '01', NULL, false, 'area-alias-01-chuong-my'),
  ('Thanh Oai', '01', NULL, false, 'area-alias-01-thanh-oai'),
  ('Thường Tín', '01', NULL, false, 'area-alias-01-thuong-tin'),
  ('Phú Xuyên', '01', NULL, false, 'area-alias-01-phu-xuyen'),
  ('Ứng Hòa', '01', NULL, false, 'area-alias-01-ung-hoa'),
  ('Mỹ Đức', '01', NULL, false, 'area-alias-01-my-duc'),
  ('Đông Anh', '01', NULL, false, 'area-alias-01-dong-anh'),
  ('Gia Lâm', '01', NULL, false, 'area-alias-01-gia-lam'),
  ('Sóc Sơn', '01', NULL, false, 'area-alias-01-soc-son'),
  ('Mê Linh', '01', NULL, false, 'area-alias-01-me-linh'),
  ('Thanh Trì', '01', NULL, false, 'area-alias-01-thanh-tri')
ON CONFLICT (seed_key) DO NOTHING;
