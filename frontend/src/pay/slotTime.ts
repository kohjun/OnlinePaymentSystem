const PARTS = /^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2})/;
const WEEKDAYS = '일월화수목금토';

/** 브라우저의 시간대로 바꾸지 않고, 예약한 곳의 시각을 적힌 그대로 읽는다. */
function read(time: string) {
  const [, year, month, day, hour, minute] = PARTS.exec(time)!;
  const weekday = WEEKDAYS[new Date(Date.UTC(Number(year), Number(month) - 1, Number(day))).getUTCDay()];
  return { date: `${year}년 ${Number(month)}월 ${Number(day)}일 (${weekday})`, clock: `${hour}:${minute}` };
}

/** 예: 2027년 1월 9일 (토) 14:00 */
export function formatTime(time: string) {
  const { date, clock } = read(time);
  return `${date} ${clock}`;
}

/** 예: 2027년 1월 9일 (토) 14:00~16:00 */
export function formatPeriod(startsAt: string, endsAt: string) {
  const start = read(startsAt);
  const end = read(endsAt);
  return `${start.date} ${start.clock}~${end.date === start.date ? end.clock : `${end.date} ${end.clock}`}`;
}

export function formatClock(time: string) {
  return read(time).clock;
}
