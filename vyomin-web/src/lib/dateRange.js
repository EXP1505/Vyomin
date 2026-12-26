const toIsoDate = (d) =>
  `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`;

// How much event history the backend keeps (vyomin.analysis.refresh.window-days).
export const HISTORY_DAYS = 30;

// Default analysis window: everything available, ending today.
export function defaultDateRange() {
  const to = new Date();
  const from = new Date(to);
  from.setDate(from.getDate() - HISTORY_DAYS);
  return { dateFrom: toIsoDate(from), dateTo: toIsoDate(to) };
}
