import { describe, expect, it } from 'vitest';

import {
  normaliseAreaText,
  resolveAreaAlias,
} from '../safety-directory/safety-directory.repository.js';

const aliases = [
  { alias_text: 'Đà Nẵng', province_code: '48', district_code: null },
  { alias_text: 'Da Nang', province_code: '48', district_code: null },
  { alias_text: 'Ngũ Hành Sơn', province_code: '48', district_code: null },
  { alias_text: 'Hà Nội', province_code: '01', district_code: null },
  { alias_text: 'Ba Đình', province_code: '01', district_code: null },
  { alias_text: 'Hồ Chí Minh', province_code: '79', district_code: null },
  { alias_text: 'HCM', province_code: '79', district_code: null },
  { alias_text: 'Quận 1', province_code: '79', district_code: null },
  { alias_text: 'Bến Nghé', province_code: '79', district_code: '760' },
  { alias_text: 'Tân Định', province_code: '79', district_code: '761' },
  { alias_text: 'Shared', province_code: '01', district_code: null },
  { alias_text: 'shared', province_code: '79', district_code: null },
];

describe('safety directory area aliases', () => {
  it('normalises case, diacritics, đ and administrative prefixes', () => {
    expect(normaliseAreaText('  Quận  Ngũ Hành Sơn ')).toBe('ngu hanh son');
    expect(normaliseAreaText('TP. HCM')).toBe('hcm');
    expect(normaliseAreaText('Thành phố Đà Nẵng')).toBe('da nang');
    expect(normaliseAreaText('Quảng Nam')).toBe('quang nam');
  });

  it.each([
    ['Ngũ Hành Sơn', '48'],
    ['ngu hanh son', '48'],
    ['Quận Ngũ Hành Sơn, Đà Nẵng', '48'],
    ['Ba Đình, Hà Nội', '01'],
    ['quận 1', '79'],
    ['Thành phố Hồ Chí Minh', '79'],
  ])('resolves %s to province %s', (text, provinceCode) => {
    expect(resolveAreaAlias(text, aliases)).toEqual({ provinceCode, districtCode: null });
  });

  it('keeps a district code when one part carries it', () => {
    expect(resolveAreaAlias('Bến Nghé, Hồ Chí Minh', aliases)).toEqual({
      provinceCode: '79',
      districtCode: '760',
    });
  });

  it.each([
    ['unknown place', 'no alias'],
    ['Ngũ Hành Sơn, Hà Nội', 'parts in two provinces'],
    ['Ba Đình, nowhere', 'one part unmatched'],
    ['Bến Nghé, Tân Định', 'two districts'],
    ['shared', 'alias text shared by two areas'],
    [' , ', 'nothing but separators'],
  ])('leaves %s unresolved (%s)', (text) => {
    expect(resolveAreaAlias(text, aliases)).toBeNull();
  });
});
