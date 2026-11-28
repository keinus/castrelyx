import { addressKey, ipPrefix, linkLocal, nonUnicast, parseAddress } from './ipPrefix';
import { observedAdapters } from './logicalAdapters';
import type { buildLogicalGraph, LogicalNode } from './logicalTopology';
import type { NetworkTopology, Route, TopologySections } from './networkTopology';
import type { Asset } from './types';

export const relationLabels = {
  direct: '인터페이스 대역', nextHop: '다음 홉', hostRoute: '호스트 경로', routed: '경유 목적지', interface: '장비 인터페이스',
  wireless: 'Wi-Fi 접속', neighbor: 'IPv6 이웃', assigned: '인터페이스 주소', member: 'IP 대역 일치'
};
type RelationKind = keyof typeof relationLabels;
export type NetworkZone = 'wan' | 'lan' | 'wifi' | 'vpn';
export type InterfacePath = { owner: string; iface: string; zone: NetworkZone; address?: string };
export type StructureRelation = { id: string; a: LogicalNode; b: LogicalNode; kind: RelationKind; evidence: string[]; path?: InterfacePath };
type Segment = { node: LogicalNode; router: string; iface: string; tables: Set<string>; prefix: NonNullable<ReturnType<typeof ipPrefix>> };
type Binding = { router: string; mac: string; address: string; name?: string; iface?: string; kind: 'wireless' | 'neighbor' | 'lease'; evidence: string };
type Reporter = { uid: string; node: LogicalNode; sections: TopologySections };
const windowMs = 600_000;
const key = (...parts: string[]) => JSON.stringify(parts);
const scopeName = (router: string, iface: string, table?: string) => [router, iface, table && '표 ' + table].filter(Boolean).join(' · ');
const timestamp = new Intl.DateTimeFormat('ko-KR', { month: 'numeric', day: 'numeric', hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23', timeZone: 'Asia/Seoul' });
const at = (date: string) => timestamp.format(Date.parse(date)) + ' KST';

function addRelation(relations: Map<string, StructureRelation>, a: LogicalNode, b: LogicalNode, kind: RelationKind, evidence: string, path?: InterfacePath) {
  if (a.id === b.id) return;
  const id = path && ['hostRoute', 'nextHop', 'routed'].includes(kind)
    ? key(kind, a.id, b.id, path.iface, path.address ?? '') : key(kind, a.id, b.id);
  const relation = relations.get(id);
  if (!relation) relations.set(id, { id, a, b, kind, evidence: [evidence], path });
  else if (!relation.evidence.includes(evidence)) relation.evidence.push(evidence);
}

function addNote(notes: Map<string, string[]>, id: string, value: string) {
  const previous = notes.get(id);
  if (!previous) notes.set(id, [value]);
  else if (!previous.includes(value)) notes.set(id, [...previous, value]);
}

function collectBindings({ uid, node, sections }: Reporter): Binding[] {
  const bindings: Binding[] = [];
  function add(mac: string | undefined, ip: string | undefined, kind: Binding['kind'], evidence: string, name?: string, iface?: string) {
    const normalized = mac?.trim().toLowerCase();
    if (!normalized || !/^(?:[a-f\d]{2}:){5}[a-f\d]{2}$/.test(normalized) || normalized === '00:00:00:00:00:00') return;
    const address = ip && parseAddress(ip) ? addressKey(ip) : '';
    bindings.push({ router: uid, mac: normalized, address, name: name?.trim() === '*' ? undefined : name?.trim(), kind, iface, evidence });
  }
  if (sections.dhcp) for (const lease of sections.dhcp.data.leases) {
    add(lease.mac, lease.address, 'lease', 'DHCP 임대 · ' + node.label + ' · ' + lease.address + ' · ' + at(sections.dhcp.observedAt), lease.hostname);
  }
  if (sections.wireless) for (const station of sections.wireless.data.stations) {
    const evidence = station.addressSource === 'arp' && station.address
      ? `Wi-Fi 접속 목록 · ${station.mac} · 수집 호스트 ARP ${station.address} · ${at(sections.wireless.observedAt)}`
      : `Wi-Fi 접속 목록 · ${station.mac} · ${at(sections.wireless.observedAt)}`;
    if (station.interface) add(station.mac, station.address, 'wireless', evidence, station.hostname, station.interface);
  }
  if (sections.ipv6) for (const neighbor of sections.ipv6.data.neighbors ?? []) {
    if (neighbor.interface && parseAddress(neighbor.address) && /^(?:REACHABLE|STALE|DELAY|PROBE|PERMANENT|NOARP)$/i.test(neighbor.state ?? '')) {
      add(neighbor.mac, neighbor.address, 'neighbor', 'IPv6 이웃 표 · ' + neighbor.address + ' · ' + neighbor.state + ' · ' + at(sections.ipv6.observedAt), undefined, neighbor.interface);
    }
  }
  return bindings;
}

export function inferLogicalStructure(inventory: NetworkTopology | null | undefined, assets: Asset[], now: number) {
  const nodes = new Map<string, LogicalNode>();
  const relations = new Map<string, StructureRelation>();
  const notes = new Map<string, string[]>();
  const segments = new Map<string, Segment>();
  const registered = new Map<string, Asset | null>();
  const byUid = new Map(assets.map(asset => [asset.assetUid, asset]));
  for (const asset of assets) if (asset.managementIp) {
    const ip = addressKey(asset.managementIp);
    registered.set(ip, registered.has(ip) ? null : asset);
  }
  const reporters: Reporter[] = [];
  const observers = new Map<string, Reporter>();
  let staleSections = 0;
  for (const { assetUid, sourceId, sections: all } of inventory?.routers ?? []) {
    if (!assetUid && !sourceId) continue;
    const uid = assetUid ?? 'observer:' + sourceId;
    const current = (name: 'routes' | 'ipv6' | 'dhcp' | 'wireless') => {
      const section = all[name];
      if (!section) return false;
      const age = now - Date.parse(section.observedAt);
      if (age >= -60_000 && age <= windowMs) return true;
      staleSections++;
      return false;
    };
    const sections: TopologySections = {
      routes: current('routes') ? all.routes : undefined, ipv6: current('ipv6') ? all.ipv6 : undefined,
      wireless: current('wireless') ? all.wireless : undefined, dhcp: current('dhcp') ? all.dhcp : undefined
    };
    if (sections.dhcp) {
      const leases = sections.dhcp.data.leases;
      const active = leases.filter(lease => !lease.expiresAt || Date.parse(lease.expiresAt) > now);
      // Station IPs and names in this collector are copied from the lease file, even when an entry has expired.
      if (active.length < leases.length && sections.wireless) {
        const bindingKey = (mac = '', address = '') => key(mac.toLowerCase(), addressKey(address));
        const valid = new Set(active.map(l => bindingKey(l.mac, l.address)));
        const expired = new Set(leases.map(l => bindingKey(l.mac, l.address)).filter(id => !valid.has(id)));
        const data = sections.wireless.data;
        sections.wireless = { ...sections.wireless, data: { ...data, stations: data.stations.map(station =>
          expired.has(bindingKey(station.mac, station.address))
            ? { ...station, address: station.addressSource === 'arp' ? station.address : undefined, hostname: undefined }
            : station) } };
      }
      sections.dhcp = { ...sections.dhcp, data: { leases: active } };
    }
    const asset = assetUid ? byUid.get(assetUid) : undefined;
    const address = asset?.managementIp ?? (sourceId && parseAddress(sourceId) ? addressKey(sourceId) : undefined);
    const reporter: Reporter = { uid, sections, node: { id: assetUid ? 'asset:' + uid : uid, label: asset?.name ?? sourceId ?? uid, address, asset, kind: 'router' } };
    reporters.push(reporter);
    if (sourceId || address) observers.set(addressKey(sourceId ?? address!), reporter);
  }

  const identities = new Map<string, { router: string; node: LogicalNode }[]>();
  const owners = new Map<string, Set<LogicalNode>>();
  const broadcasts = new Map<string, Set<string>>();
  const defaultInterfaces = new Map<string, Set<string>>();
  const egress = new Map(reporters.map(router => [router.uid, new Set(
    [router.sections.routes, router.sections.ipv6].flatMap(s => s?.data.routes ?? [])
      .filter(row => (!row.type || row.type === 'unicast') && row.table !== 'local' && row.table !== '255'
        && (row.destination === 'default' || Boolean(row.destination && ipPrefix(row.destination)?.width === 0))).map(row => row.interface)
  )]));
  function interfacePath(router: Reporter, iface: string, address?: string): InterfacePath {
    const radio = router.sections.wireless?.data.radios.some(r => r.interface === iface)
      || router.sections.wireless?.data.stations.some(s => s.interface === iface);
    const tunnel = /^(?:wg|tun|tap|tailscale|zt)[\w.-]*\d[\w.-]*$/i.test(iface);
    const zone = radio ? 'wifi' : tunnel ? 'vpn' : egress.get(router.uid)?.has(iface) ? 'wan' : 'lan';
    return { owner: router.node.id, iface, zone, address };
  }
  function identify(ip: string, router: string, node: LogicalNode) {
    const values = identities.get(ip) ?? [];
    if (!values.some(v => v.router === router && v.node.id === node.id)) values.push({ router, node });
    identities.set(ip, values);
  }
  function own(router: Reporter, raw: string, evidence: string) {
    const ip = addressKey(raw.split('/')[0]);
    if (!parseAddress(ip) || nonUnicast(ip) || linkLocal(ip)) return;
    nodes.set(router.node.id, router.node);
    addNote(notes, router.node.id, evidence);
    identify(ip, router.uid, router.node);
    const candidates = owners.get(ip) ?? new Set();
    candidates.add(router.node);
    owners.set(ip, candidates);
  }
  function iface(router: Reporter, name: string, evidence: string) {
    const id = 'interface:' + key(router.uid, name);
    const ssid = router.sections.wireless?.data.radios.find(radio => radio.interface === name)?.ssid;
    const node = nodes.get(id) ?? { id, label: ssid || name, subtitle: ssid ? name : router.node.label, kind: 'interface' };
    nodes.set(id, node);
    nodes.set(router.node.id, router.node);
    addRelation(relations, router.node, node, 'interface', evidence, interfacePath(router, name));
    return node;
  }
  function direct(router: Reporter, name: string, prefix: Segment['prefix'], table: string, evidence: string) {
    const id = 'prefix:' + key(router.uid, name, prefix.cidr);
    const node: LogicalNode = nodes.get(id) ?? { id, label: prefix.cidr, subtitle: name + ' · ' + router.node.label, kind: 'subnet' };
    const segment = segments.get(id) ?? { node, router: router.uid, iface: name, tables: new Set<string>(), prefix };
    if (table) segment.tables.add(table);
    segments.set(id, segment);
    nodes.set(id, node);
    nodes.set(router.node.id, router.node);
    addRelation(relations, router.node, node, 'direct', evidence, interfacePath(router, name));
  }

  const via: { router: Reporter; row: Route; prefix?: Segment['prefix']; evidence: string }[] = [];
  const hosts: { router: Reporter; row: Route; address: string; evidence: string }[] = [];
  for (const router of reporters) {
    const { routes, ipv6, wireless } = router.sections;
    for (const item of ipv6?.data.addresses ?? []) {
      if (!item.interface || !item.address) continue;
      const evidence = 'IPv6 인터페이스 주소 · ' + item.interface + ' · ' + item.address + ' · ' + at(ipv6!.observedAt);
      own(router, item.address, evidence);
      const ip = addressKey(item.address.split('/')[0]);
      const prefix = ipPrefix(item.address);
      if (prefix && prefix.width > 0 && prefix.width < prefix.bits && !nonUnicast(ip) && !linkLocal(ip)) {
        direct(router, item.interface, prefix, '', evidence);
      }
    }
    for (const snapshot of [routes, ipv6]) {
      if (!snapshot) continue;
      for (const row of snapshot.data.routes ?? []) {
        if (!row.destination) continue;
        if (row.type === 'broadcast') {
          const ip = addressKey(row.destination.split('/')[0]);
          const sources = broadcasts.get(ip) ?? new Set();
          sources.add(router.uid);
          broadcasts.set(ip, sources);
          continue;
        }
        if (row.type === 'local') {
          const local = ipPrefix(row.destination);
          if (local && local.width === local.bits) own(router, row.destination, '장비 로컬 주소 · ' + row.destination + ' · ' + at(snapshot.observedAt));
          continue;
        }
        if (row.type && row.type !== 'unicast' || row.table === 'local' || row.table === '255' || !row.interface) continue;
        const prefix = row.destination === 'default' ? undefined : ipPrefix(row.destination);
        if (!prefix && row.destination !== 'default') continue;
        const ip = prefix?.cidr.split('/')[0];
        if (ip && prefix!.width > 0 && (nonUnicast(ip) || linkLocal(ip))) continue;
        const table = row.table || 'main';
        if ((!prefix || prefix.width === 0) && router.node.address) {
          const defaults = defaultInterfaces.get(router.node.address) ?? new Set();
          defaults.add(row.interface);
          defaultInterfaces.set(router.node.address, defaults);
        }
        const evidence = ['경로표', scopeName(router.node.label, row.interface, table), row.destination,
          row.gateway && 'via ' + row.gateway, row.metric && 'metric ' + row.metric, at(snapshot.observedAt)].filter(Boolean).join(' · ');
        if (row.gateway) {
          if (parseAddress(row.gateway) && !nonUnicast(addressKey(row.gateway))) via.push({ router, row, prefix, evidence });
        } else if (!prefix || prefix.width === 0) iface(router, row.interface, evidence);
        else if (prefix.width === prefix.bits) hosts.push({ router, row, address: ip!, evidence });
        else direct(router, row.interface, prefix, table, evidence);
      }
    }
    for (const radio of wireless?.data.radios ?? []) if (radio.interface) {
      iface(router, radio.interface, 'Wi-Fi 인터페이스 · ' + radio.interface + ' · ' + at(wireless!.observedAt));
    }
  }

  // Claims are scoped to the reporter. An address repeated in two independent inventories cannot identify a device by itself.
  const bindingGroups = new Map<string, Binding[]>();
  const claims = new Map<string, Set<string>>();
  const adapters = observedAdapters(inventory?.interfaces ?? [], byUid, now);
  staleSections += adapters.stale;
  for (const { node, adapter, ip } of adapters.rows) {
    nodes.set(node.id, nodes.get(node.id) ?? node);
    identify(ip, 'agent:' + adapter.sourceId, nodes.get(node.id)!);
  }
  for (const reporter of reporters) for (const binding of collectBindings(reporter)) {
    const id = key(binding.router, binding.mac);
    const group = bindingGroups.get(id) ?? [];
    group.push(binding);
    bindingGroups.set(id, group);
    if (binding.address) {
      const ids = claims.get(binding.address) ?? new Set();
      ids.add(id);
      claims.set(binding.address, ids);
    }
  }
  const reported = new Map(reporters.map(r => [r.uid, r]));
  const memberships: { node: LogicalNode; address: string; router: string; evidence: string }[] = [];
  for (const [id, group] of bindingGroups) {
    const first = group[0];
    const reporter = reported.get(first.router)!;
    const addresses = [...new Set(group.map(b => b.address).filter(Boolean))].sort();
    const matches = new Set(addresses.filter(ip => claims.get(ip)?.size === 1 && !linkLocal(ip)).map(ip => registered.get(ip)).filter((a): a is Asset => Boolean(a)));
    const asset = matches.size === 1 && !addresses.some(ip => registered.get(ip) === null) ? [...matches][0] : undefined;
    const address = asset?.managementIp ?? addresses.find(ip => !ip.includes(':')) ?? addresses[0];
    const agentNodes = new Map((adapters.byMac.get(first.mac) ?? []).filter(r => addresses.includes(r.ip) && claims.get(r.ip)?.size === 1)
      .map(r => [r.node.id, r.node]));
    const agent = agentNodes.size === 1 ? agentNodes.values().next().value : undefined;
    const node: LogicalNode = asset && reported.get(asset.assetUid)?.node || (agent && (!asset || agent.id === 'asset:' + asset.assetUid) && agent) || { id: asset ? 'asset:' + asset.assetUid : 'device-mac:' + id,
      label: asset?.name ?? group.find(b => b.name)?.name ?? address ?? first.mac, address, asset, kind: 'device' };
    node.mac ??= first.mac;
    nodes.set(node.id, node);
    for (const binding of group) {
      if (binding.address) {
        identify(binding.address, first.router, node);
        memberships.push({ node, address: binding.address, router: first.router, evidence: binding.evidence });
      }
      if (binding.kind === 'lease') addNote(notes, node.id, binding.evidence);
      else addRelation(relations, iface(reporter, binding.iface!, binding.evidence), node, binding.kind, binding.evidence);
    }
  }
  const matchCache = new Map<string, Segment[]>();
  function matches(ip: string, router?: string) {
    const cacheKey = key(router ?? '', ip);
    const cached = matchCache.get(cacheKey);
    if (cached) return cached;
    const address = parseAddress(ip);
    const domains = new Map<string, Segment[]>();
    if (address && !linkLocal(ip) && !nonUnicast(ip)) for (const seg of segments.values()) {
      if ((router && router !== seg.router) || seg.prefix.bits !== address.bits ||
        address.value >> seg.prefix.shift !== seg.prefix.base >> seg.prefix.shift) continue;
      for (const table of seg.tables.size ? seg.tables : ['main']) {
        const domain = key(seg.router, table);
        const best = domains.get(domain);
        if (!best || best[0].prefix.width < seg.prefix.width) domains.set(domain, [seg]);
        else if (best[0].prefix.width === seg.prefix.width) best.push(seg);
      }
    }
    const result = [...new Set([...domains.values()].flat())];
    matchCache.set(cacheKey, result);
    return result;
  }
  function resolve(ip: string, router?: string) {
    const all = identities.get(ip) ?? [];
    let local = router ? all.filter(v => v.router === router) : all;
    if (router && !local.length && matches(ip).length <= 1) local = all.filter(v => v.router.startsWith('agent:'));
    const distinct = new Map(local.map(v => [v.node.id, v.node]));
    const candidates = matches(ip, router);
    const ambiguous = distinct.size > 1 || candidates.length > 1 || (!router && linkLocal(ip));
    return { node: distinct.size === 1 && (!ambiguous || Boolean(router && !linkLocal(ip))) ? local[0].node : undefined,
      candidates, ambiguous };
  }
  // Equal prefixes observed on hosts describe a logical address range. They do not imply a common switch or gateway.
  const routerSegments = [...segments.values()];
  const duplicateRanges = new Set(adapters.rows.filter(r => (adapters.byIp.get(r.ip)?.size ?? 0) > 1).map(r => r.prefix.cidr));
  for (const { node, adapter, ip, prefix } of adapters.rows) {
    const evidence = '에이전트 인터페이스 · ' + adapter.sourceId + ' · ' + adapter.name + ' · ' + ip + '/' + prefix.width + ' · ' + at(adapter.observedAt);
    if (prefix.width === prefix.bits) { addNote(notes, node.id, evidence); continue; }
    const options = routerSegments.filter(s => s.prefix.cidr === prefix.cidr);
    const conflicted = options.length > 1 || duplicateRanges.has(prefix.cidr);
    if (options.length === 1 && !conflicted) {
      addRelation(relations, options[0].node, node, 'member', evidence);
      continue;
    }
    const domain = conflicted ? key(adapter.sourceId, adapter.name) : 'agent';
    const id = 'range:' + key(domain, prefix.cidr);
    const range: LogicalNode = nodes.get(id) ?? { id, label: prefix.cidr, kind: 'subnet', subtitle: conflicted ? scopeName(node.label, adapter.name) : '에이전트 주소 범위' };
    nodes.set(id, range);
    addRelation(relations, range, node, 'assigned', evidence);
    addNote(notes, range.id, '인터페이스에 설정된 주소에서 확인한 범위입니다. 같은 물리 링크인지 여부는 알 수 없습니다.');
    if (conflicted) addNote(notes, node.id, '여러 망에서 같은 주소 범위가 관측되어 라우터를 특정할 수 없습니다.');
    else segments.set(id, { node: range, router: 'agent-range:' + prefix.cidr, iface: '', prefix, tables: new Set() });
  }
  matchCache.clear();
  for (const { router, row, address, evidence } of hosts) {
    const resolved = resolve(address, router.uid).node;
    const knownHost = resolved?.id.startsWith('route-host:') && resolved.subtitle !== row.interface ? undefined : resolved;
    const host: LogicalNode = knownHost ?? { id: 'route-host:' + key(router.uid, row.interface!, address),
      label: address, address, subtitle: row.interface, kind: 'device' };
    nodes.set(router.node.id, router.node);
    nodes.set(host.id, host);
    identify(address, router.uid, host);
    addRelation(relations, router.node, host, 'hostRoute', evidence, interfacePath(router, row.interface!, address));
  }
  for (const { router, row, prefix, evidence } of via) {
    const ip = addressKey(row.gateway!);
    const name = row.interface!;
    const id = 'hop:' + key(router.uid, name, ip);
    const owning = owners.get(ip);
    const neighbor = resolve(ip, router.uid).node;
    const known = !linkLocal(ip) && neighbor?.kind !== 'gateway' && neighbor;
    const owner = owning?.size === 1 && !claims.has(ip) ? [...owning][0] : undefined;
    const domains = matches(ip);
    const ownerMatch = owner && domains.every(s => s.router === router.uid || reported.get(s.router)?.node.id === owner.id) ? owner : undefined;
    const hop: LogicalNode = known || ownerMatch || nodes.get(id) || { id, label: ip, address: ip, subtitle: name, kind: 'gateway' };
    nodes.set(router.node.id, router.node);
    nodes.set(hop.id, hop);
    if (!linkLocal(ip)) identify(ip, router.uid, hop);
    const egress = matches(ip, router.uid).filter(s => s.iface === name && (!s.tables.size || s.tables.has(row.table || 'main')));
    const from = egress.length === 1 ? egress[0].node : router.node;
    const path = interfacePath(router, name);
    addRelation(relations, from, hop, 'nextHop', evidence + (hop === ownerMatch ? ' · 다음 홉과 ' + hop.label + '의 수집 주소 일치' : ''), path);
    if (prefix && prefix.width > 0) {
      const destId = 'routed:' + key(router.uid, row.table || 'main', prefix.cidr);
      const dest: LogicalNode = nodes.get(destId) ?? { id: destId, label: prefix.cidr, subtitle: '경유 목적지 · ' + router.node.label, kind: 'subnet' };
      nodes.set(destId, dest);
      addRelation(relations, hop, dest, 'routed', evidence, path);
    }
  }
  for (const m of memberships) {
    if (m.node.kind === 'router') continue;
    const candidates = matches(m.address, m.router);
    if (candidates.length === 1) addRelation(relations, candidates[0].node, m.node, 'member', m.evidence);
    else if (candidates.length > 1) addNote(notes, m.node.id, '주소가 여러 인터페이스 대역과 일치하여 소속을 확정할 수 없습니다.');
  }
  function isBroadcast(ip: string, scope?: string) {
    if (ip.includes(':')) return false;
    const explicit = broadcasts.get(ip);
    const candidates = matches(ip, scope);
    if (explicit && (scope ? explicit.has(scope) : candidates.every(s => explicit.has(s.router)))) return true;
    if (!candidates.length) return false;
    const address = parseAddress(ip)!;
    return candidates.every(s => s.prefix.width <= 30 && s.prefix.base + (1n << s.prefix.shift) - 1n === address.value);
  }
  for (const ip of identities.keys()) {
    const node = resolve(ip).node;
    if (node && ip !== node.address && (node.kind === 'router' || node.kind === 'device')) (node.aliases ??= []).push(ip);
  }
  return { nodes, relations, notes, resolve, isBroadcast, observers, defaultInterfaces, staleSections };
}

export type LogicalStructure = ReturnType<typeof inferLogicalStructure>;
type TrafficGraph = ReturnType<typeof buildLogicalGraph>;

export function composeLogicalMap(structure: LogicalStructure, traffic: TrafficGraph, query: string) {
  const nodes = new Map(structure.nodes);
  const relations = new Map(structure.relations);
  const notes = new Map(structure.notes);
  for (const node of traffic.nodes) if (!nodes.has(node.id)) nodes.set(node.id, node);
  for (const { node, address, router } of traffic.endpoints) {
    if (node.kind !== 'device' || nodes.get(node.id)?.kind === 'router') continue;
    const { candidates, ambiguous } = structure.resolve(address, router);
    if (ambiguous) addNote(notes, node.id, '같은 주소를 사용할 수 있는 망 또는 장비가 여러 개여서 소속을 확정할 수 없습니다.');
    else if (candidates.length === 1 && !structure.relations.has(key('member', candidates[0].node.id, node.id))
      && !structure.relations.has(key('assigned', candidates[0].node.id, node.id))) {
      addRelation(relations, candidates[0].node, node, 'member', '통신에서 관측한 IP ' + address + ' · 수집 대역 ' + candidates[0].prefix.cidr);
    }
  }
  let visible = [...nodes.values()];
  let wires = [...relations.values()];
  if (query) {
    const selected = new Set(visible.filter(n => [n.label, n.address, n.mac, n.subtitle, ...(n.aliases ?? [])].some(s => s?.toLowerCase().includes(query))).map(n => n.id));
    const include = new Set([...selected, ...traffic.nodes.map(n => n.id)]);
    for (const r of wires) if (selected.has(r.a.id)) include.add(r.b.id);
    const parents = new Map<string, string[]>();
    for (const { a, b } of wires) {
      const list = parents.get(b.id) ?? [];
      list.push(a.id);
      parents.set(b.id, list);
    }
    for (const id of include) for (const parent of parents.get(id) ?? []) include.add(parent);
    visible = visible.filter(n => include.has(n.id));
    wires = wires.filter(r => include.has(r.a.id) && include.has(r.b.id));
  }
  return { ...traffic, nodes: visible, relations: wires, notes };
}
