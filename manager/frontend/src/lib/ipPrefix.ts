export function addressKey(input: string) {
  const address = input.trim();
  if (!address.includes(':')) return address;
  try {
    const canonical = new URL('http://[' + address + ']/').hostname.slice(1, -1);
    const mapped = /^::ffff:([\da-f]{1,4}):([\da-f]{1,4})$/.exec(canonical);
    if (!mapped) return canonical;
    return mapped.slice(1).flatMap(word => {
      const part = parseInt(word, 16);
      return [part >> 8, part & 255];
    }).join('.');
  } catch {
    return address.toLowerCase();
  }
}

export function ipv4(address: string) {
  const parts = address.split('.');
  if (parts.length !== 4 || parts.some(part => !/^\d{1,3}$/.test(part) || Number(part) > 255)) return undefined;
  return parts.reduce((value, part) => value * 256 + Number(part), 0);
}

export function parseAddress(input: string) {
  const address = addressKey(input);
  if (!address.includes(':')) {
    const value = ipv4(address);
    return value === undefined ? undefined : { bits: 32, value: BigInt(value) };
  }
  if (!/^[\da-f:]+$/.test(address)) return undefined;
  const halves = address.split('::');
  const left = halves[0] ? halves[0].split(':') : [];
  const right = halves[1] ? halves[1].split(':') : [];
  const missing = 8 - left.length - right.length;
  if (halves.length > 2 || (halves.length === 2 ? missing < 1 : missing !== 0)
    || [...left, ...right].some(word => !/^[\da-f]{1,4}$/.test(word))) return undefined;
  const words = [...left, ...Array<string>(missing).fill('0'), ...right];
  return { bits: 128, value: BigInt('0x' + words.map(word => word.padStart(4, '0')).join('')) };
}

export function ipPrefix(destination: string) {
  const [address, length, extra] = destination.split('/');
  const ip = parseAddress(address);
  if (!ip || extra !== undefined || (length !== undefined && !/^\d{1,3}$/.test(length))) return undefined;
  const width = length === undefined ? ip.bits : Number(length);
  if (width > ip.bits) return undefined;
  const shift = BigInt(ip.bits - width);
  const base = ip.value >> shift << shift;
  const network = ip.bits === 32
    ? [24, 16, 8, 0].map(bit => Number(base >> BigInt(bit) & 255n)).join('.')
    : addressKey(base.toString(16).padStart(32, '0').match(/.{4}/g)!.join(':'));
  return { bits: ip.bits, width, shift, base, cidr: network + '/' + width };
}

/** These addresses have meaning only within one host, link, or multicast group. */
export function linkLocal(address: string) {
  return /^fe[89ab][\da-f]:|^169\.254\./i.test(address);
}

export function nonUnicast(address: string) {
  return /^(?:127\.|0\.|(?:22[4-9]|23\d)\.|ff[\da-f]{2}:)/i.test(address)
    || ['::', '::1', '255.255.255.255'].includes(address);
}
