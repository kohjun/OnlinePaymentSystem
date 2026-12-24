/** 'YYYY-MM-DDTHH:mm'. datetime-local 입력이 쓰는 형식이며 시간대가 없다. */
type Clock = string;

export const DEFAULT_TIME_ZONE = 'Asia/Seoul';

const MINUTE = 60_000;
const toUtc = (clock: Clock) => Date.parse(`${clock}Z`);
/** @return 네 자리 연도로 적을 수 없는 시각이면 빈 문자열 */
const toClock = (utc: number): Clock => {
  const time = new Date(utc);
  return time.getUTCFullYear() <= 9999 ? time.toISOString().slice(0, 16) : '';
};

export const minutesBetween = (from: Clock, to: Clock) => (toUtc(to) - toUtc(from)) / MINUTE;
export const addMinutes = (clock: Clock, minutes: number): Clock => toClock(toUtc(clock) + minutes * MINUTE);

/** @return 그 시각에 그 시간대가 UTC보다 앞선 분 */
function offsetAt(instant: number, timeZone: string) {
  const name = new Intl.DateTimeFormat('en-US', { timeZone, timeZoneName: 'longOffset' })
    .formatToParts(instant).find(part => part.type === 'timeZoneName')!.value;
  const [, sign, hours, minutes] = /GMT(?:([+-])(\d{2}):(\d{2}))?/.exec(name)!;
  return sign ? (sign === '-' ? -1 : 1) * (Number(hours) * 60 + Number(minutes)) : 0;
}

/** 입력한 시각을 브라우저의 시간대가 아니라 {@code timeZone}의 시각으로 읽어 오프셋을 붙인다. */
export function withOffset(clock: Clock, timeZone: string) {
  const utc = toUtc(clock);
  // 서머타임이 바뀌는 날에는 어림한 순간의 오프셋이 다를 수 있어, 어림한 결과로 한 번 더 구한다.
  const guess = offsetAt(utc, timeZone);
  const offset = offsetAt(utc - guess * MINUTE, timeZone);
  const two = (value: number) => String(value).padStart(2, '0');
  return `${clock}:00${offset < 0 ? '-' : '+'}${two(Math.floor(Math.abs(offset) / 60))}:${two(Math.abs(offset) % 60)}`;
}
