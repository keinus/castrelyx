import type { LogicalEdge } from './logicalTopology';

export type NodeTraffic = { tx: number | null; rx: number | null };

export const minTrafficDiameter = 88;
export const maxTrafficDiameter = 156;
const maxSizeBytes = 1024 ** 3;
const number = new Intl.NumberFormat('ko-KR', { maximumFractionDigits: 1 });

export function logicalNodeTraffic(edges: LogicalEdge[]) {
  const totals = new Map<string, NodeTraffic>();

  function add(id: string, direction: keyof NodeTraffic, bytes: number | null | undefined) {
    if (bytes == null || !Number.isFinite(bytes) || bytes < 0) return;
    const total = totals.get(id) ?? { tx: null, rx: null };
    total[direction] = (total[direction] ?? 0) + bytes;
    totals.set(id, total);
  }

  for (const { from, to, records } of edges) {
    for (const record of records) {
      if (record.captureSource === 'connections') continue;
      add(from.id, 'tx', record.bytesOut);
      add(to.id, 'rx', record.bytesOut);
      add(to.id, 'tx', record.bytesBack);
      add(from.id, 'rx', record.bytesBack);
    }
  }
  return totals;
}

export function trafficDiameter(traffic?: NodeTraffic) {
  const bytes = (traffic?.tx ?? 0) + (traffic?.rx ?? 0);
  const fraction = Math.log1p(Math.min(bytes, maxSizeBytes) / 1024) / Math.log1p(maxSizeBytes / 1024);
  return Math.round(minTrafficDiameter + (maxTrafficDiameter - minTrafficDiameter) * fraction);
}

export function formatBytes(value: number | null | undefined) {
  if (value == null) return '—';
  if (value >= 1024 ** 3) return `${number.format(value / 1024 ** 3)} GiB`;
  if (value >= 1024 ** 2) return `${number.format(value / 1024 ** 2)} MiB`;
  if (value >= 1024) return `${number.format(value / 1024)} KiB`;
  return `${number.format(value)} B`;
}
