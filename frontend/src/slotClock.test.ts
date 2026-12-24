import { describe, expect, it } from 'vitest';
import { addMinutes, minutesBetween, withOffset } from './slotClock';

describe('slot clock', () => {
  it.each([
    ['2027-01-09T14:00', 'Asia/Seoul', '2027-01-09T14:00:00+09:00'],
    ['2027-01-09T14:00', 'UTC', '2027-01-09T14:00:00+00:00'],
    ['2027-01-09T14:00', 'Asia/Kolkata', '2027-01-09T14:00:00+05:30'],
    ['2027-01-09T14:00', 'America/St_Johns', '2027-01-09T14:00:00-03:30'],
    // 2027년 3월 14일 02:00에 서머타임을 시작하고 11월 7일 02:00에 끝낸다.
    ['2027-03-14T01:30', 'America/New_York', '2027-03-14T01:30:00-05:00'],
    ['2027-03-14T03:30', 'America/New_York', '2027-03-14T03:30:00-04:00'],
    ['2027-11-07T00:30', 'America/New_York', '2027-11-07T00:30:00-04:00'],
    ['2027-11-07T02:30', 'America/New_York', '2027-11-07T02:30:00-05:00']
  ])('reads %s as the time in %s', (clock, timeZone, expected) => {
    expect(withOffset(clock, timeZone)).toBe(expected);
  });

  it('moves across days and gives up on years a form cannot show', () => {
    expect(addMinutes('2027-12-31T23:30', 60)).toBe('2028-01-01T00:30');
    expect(minutesBetween('2027-12-31T23:30', '2028-01-01T00:30')).toBe(60);
    expect(addMinutes('9999-12-31T23:30', 60)).toBe('');
  });
});
