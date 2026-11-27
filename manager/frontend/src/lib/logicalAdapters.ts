import { addressKey, ipPrefix, linkLocal, nonUnicast } from './ipPrefix';
import type { LogicalNode } from './logicalTopology';
import type { ObservedInterface } from './networkTopology';
import type { Asset } from './types';

export function observedAdapters(adapters: ObservedInterface[], assets: ReadonlyMap<string, Asset>, now: number) {
  type Address = { node: LogicalNode; adapter: ObservedInterface; ip: string; prefix: NonNullable<ReturnType<typeof ipPrefix>> };
  const rows: Address[] = [];
  const byMac = new Map<string, Address[]>();
  const byIp = new Map<string, Set<string>>();
  const hosts = new Map<string, LogicalNode>();
  let stale = 0;
  for (const adapter of adapters) {
    const age = now - Date.parse(adapter.observedAt);
    // The network collector sends changes between hourly full snapshots.
    if (!(age >= -60000 && age <= 2 * 60 * 60 * 1000)) { stale++; continue; }
    if (!adapter.assetUid || !adapter.name) continue;
    const asset = assets.get(adapter.assetUid);
    const id = 'asset:' + adapter.assetUid;
    for (const raw of adapter.addresses) {
      const prefix = ipPrefix(raw);
      const ip = addressKey(raw.split('/')[0]);
      if (!prefix || !prefix.width || nonUnicast(ip) || linkLocal(ip)) continue;
      const node: LogicalNode = hosts.get(id) ?? { id, kind: 'device', label: asset?.name ?? adapter.assetUid, asset, address: asset?.managementIp ?? ip };
      hosts.set(id, node);
      const row = { node, adapter, ip, prefix };
      rows.push(row);
      const claims = byIp.get(ip) ?? new Set();
      claims.add(JSON.stringify([id, adapter.name]));
      byIp.set(ip, claims);
      if (adapter.mac) {
        const mac = adapter.mac.trim().toLowerCase();
        const bindings = byMac.get(mac) ?? [];
        bindings.push(row);
        byMac.set(mac, bindings);
      }
    }
  }
  return { rows, byMac, byIp, stale };
}
