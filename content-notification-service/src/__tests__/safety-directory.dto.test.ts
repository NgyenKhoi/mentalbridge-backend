import { describe, expect, it } from 'vitest';

import {
  SafetyDirectoryEntryWriteSchema,
  SafetyDirectoryLookupSchema,
  SafetyDirectoryLocationSchema,
} from '../safety-directory/safety-directory.dto.js';

describe('safety directory location validation', () => {
  const write = {
    name: 'Synthetic facility',
    type: 'FACILITY',
    phone: 'not-dialable',
    address: 'Synthetic address',
    coverage: [
      {
        level: 'PROVINCE',
        provinceCode: '79',
        provinceName: 'Synthetic province',
        districtCode: null,
        districtName: null,
      },
    ],
    sourceName: 'Synthetic source',
    sourceReference: 'test',
    sourceRetrievedAt: '2026-09-01T00:00:00Z',
  };

  it.each([undefined, null, { latitude: 90, longitude: -180 }])(
    'accepts optional nullable admin facility location %#',
    (location) => {
      expect(SafetyDirectoryEntryWriteSchema.safeParse({ ...write, location }).success).toBe(true);
    },
  );

  it.each([{ latitude: 1 }, { latitude: 91, longitude: 1 }, { latitude: 0, longitude: Infinity }])(
    'rejects malformed admin facility location %#',
    (location) => {
      expect(SafetyDirectoryEntryWriteSchema.safeParse({ ...write, location }).success).toBe(false);
    },
  );
  it.each([
    { provinceCode: '79' },
    { provinceCode: '79', districtCode: '760' },
    { manualLocation: 'Hà Nội' },
    { nearLocation: { latitude: 10.77777, longitude: 106.66666 } },
    { nearLocation: { latitude: -90, longitude: -180 } },
    { nearLocation: { latitude: 90, longitude: 180 } },
  ])('accepts one supported input %#', (input) => {
    expect(SafetyDirectoryLookupSchema.safeParse(input).success).toBe(true);
  });

  it.each([
    {},
    { provinceCode: '79', manualLocation: 'Hà Nội' },
    { provinceCode: '79', nearLocation: { latitude: 0, longitude: 0 } },
    { manualLocation: 'Hà Nội', nearLocation: { latitude: 0, longitude: 0 } },
    { provinceCode: '79', manualLocation: 'Hà Nội', nearLocation: { latitude: 0, longitude: 0 } },
    { districtCode: '760', nearLocation: { latitude: 0, longitude: 0 } },
    { nearLocation: null },
    { nearLocation: { latitude: 1 } },
    { nearLocation: { latitude: '1', longitude: 1 } },
    { nearLocation: { latitude: 91, longitude: 1 } },
    { nearLocation: { latitude: 1, longitude: -181 } },
    { nearLocation: { latitude: Infinity, longitude: 0 } },
    { nearLocation: { latitude: NaN, longitude: 0 } },
  ])('rejects missing, ambiguous or invalid input %#', (input) => {
    expect(SafetyDirectoryLookupSchema.safeParse(input).success).toBe(false);
  });

  it('keeps coordinate values out of validation messages', () => {
    const result = SafetyDirectoryLocationSchema.safeParse({
      latitude: 90.12345,
      longitude: 180.54321,
    });
    expect(result.success).toBe(false);
    expect(JSON.stringify(result.error?.issues)).not.toMatch(/90.12345|180.54321/);
  });
});
