// Java accepts fixed offsets (including seconds) that Intl does not parse as zone names.
// Use the pinned offset for those calendars; named regions still need their DST rules.
function siteDate(
  ms: number,
  zone: string,
  fixedSeconds: number | null | undefined,
  clock: boolean
) {
  return new Intl.DateTimeFormat(clock ? "zh-CN" : "sv-SE", {
    timeZone: fixedSeconds != null || zone === "Z" ? "UTC" : zone,
    year: "numeric",
    month: "2-digit",
    day: "2-digit",
    ...(clock
      ? ({
          hour: "2-digit",
          minute: "2-digit",
          second: "2-digit",
          hour12: false
        } as const)
      : {})
  }).format(ms + (fixedSeconds ?? 0) * 1000);
}
export function siteDay(ms: number, zone: string, fixedSeconds?: number | null) {
  return siteDate(ms, zone, fixedSeconds, false);
}
export function siteTime(ms: number, zone: string, fixedSeconds?: number | null) {
  return siteDate(ms, zone, fixedSeconds, true);
}
