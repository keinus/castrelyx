import json
import unittest
from datetime import datetime, timedelta, timezone

from inventory import connection_snapshot, inventory_data, parse_sections, parse_connections, parse_leases, parse_wireless, security_rows


class InventoryTest(unittest.TestCase):
    def test_empty_sections_keep_their_exit_status(self):
        sections = parse_sections('@@ dhcp\n\n@@exit 0\n@@ security\n\n@@exit 1\n')
        self.assertEqual(sections, {'dhcp': (0, ''), 'security': (1, '')})
        with self.assertRaisesRegex(ValueError, 'Incomplete'):
            parse_sections('@@ dhcp\n192.0.2.1')

    def test_connection_distinguishes_snat_dnat_and_ordinary_connections(self):
        text = '\n'.join((
            'ipv4 2 tcp 6 23 ESTABLISHED src=192.0.2.2 dst=203.0.113.5 sport=1234 dport=443 src=203.0.113.5 dst=198.51.100.1 sport=443 dport=5678 [ASSURED]',
            'ipv4 2 udp 17 31 src=203.0.113.5 dst=198.51.100.1 sport=3055 dport=53 [UNREPLIED] src=192.0.2.2 dst=203.0.113.5 sport=8053 dport=3055',
            'ipv6 10 icmpv6 58 21 src=2001:db8::1 dst=2001:db8::2 type=128 src=2001:db8::2 dst=2001:db8::1 type=129',
        ))
        snat, dnat, ordinary = parse_connections(text)
        self.assertEqual((snat['nat'], snat['translatedSource'], snat['state']),
                         ('SNAT', '198.51.100.1:5678', 'ESTABLISHED'))
        self.assertEqual((dnat['nat'], dnat['translatedDestination'], dnat['state']),
                         ('DNAT', '192.0.2.2:8053', 'UNREPLIED'))
        self.assertEqual((ordinary['nat'], ordinary['destination']), ('', '2001:db8::2'))

    def test_connection_history_uses_original_source_and_post_dnat_destination(self):
        flow = ('ipv4 2 tcp 6 30 ESTABLISHED src=203.0.113.5 dst=198.51.100.1 sport=3000 dport=443 '
                'src=192.0.2.9 dst=203.0.113.5 sport=8443 dport=3000 [ASSURED]')
        now = datetime(2026, 11, 14, 4, 30, tzinfo=timezone.utc)
        history = []
        parse_connections(flow, history)
        parse_connections(flow.replace('6 30 ESTABLISHED', '6 29 CLOSE'), history)
        snapshot = connection_snapshot(history, '192.0.2.1', now)
        connection = json.loads(snapshot['payload'])[0]
        self.assertEqual(snapshot['observed_at'], '2026-11-14 04:30:00.000')
        self.assertEqual(connection['sourceIp'], '203.0.113.5')
        self.assertEqual((connection['destinationIp'], connection['destinationPort']), ('192.0.2.9', 8443))
        self.assertEqual((connection['originalDestinationIp'], connection['originalDestinationPort']), ('198.51.100.1', 443))
        self.assertEqual(history[0]['id'], history[1]['id'])
        self.assertEqual(len(json.loads(snapshot['payload'])), 1)
        parse_connections(flow.replace('sport=3000', 'sport=3001').replace('dport=3000', 'dport=3001'), history)
        self.assertNotEqual(history[0]['id'], history[2]['id'])

    def test_connections_mark_a_router_wan_address_from_its_connected_route(self):
        routes = ('default via 198.51.100.1 dev eth4\n'
                  '198.51.100.0/24 dev eth4 proto kernel scope link src 198.51.100.7\n'
                  '192.0.2.0/24 dev br0 proto kernel scope link src 192.0.2.1')
        conn = ('ipv4 2 udp 17 20 src=198.51.100.7 dst=203.0.113.8 sport=123 dport=123 '
                'src=203.0.113.8 dst=198.51.100.7 sport=123 dport=123')
        history = []
        inventory_data({'routes': (0, routes), 'route_rules': (0, ''), 'connections': (0, conn)}, history)
        self.assertTrue(history[0]['routerSource'])
        self.assertFalse(history[0]['routerDestination'])

    def test_station_joins_to_lease_and_preserves_signal_and_rates(self):
        leases = parse_leases('1794632400 02:00:00:00:00:01 192.0.2.2 test-client *')
        self.assertEqual(leases[0]['hostname'], 'test-client')
        data = parse_wireless('''RADIO eth5
SSID: "example wifi"
noise: -84 dBm Channel: 2
BSSID: 02:00:00:00:01:01 Capability: ESS
Chanspec: 2.4GHz channel 2 20MHz (0x1002)
QBSS Channel Utilization: 0x66 (40 %)
STATION 02:00:00:00:00:01
-39
in network 207 seconds
state: AUTHENTICATED ASSOCIATED AUTHORIZED
rate of last tx pkt: 65000 kbps - 19500 kbps
rate of last rx pkt: 6000 kbps
''', leases)
        self.assertEqual((data['radios'][0]['ssid'], data['radios'][0]['utilizationPct']), ('example wifi', 40))
        self.assertIn('Chanspec: 2.4GHz', data['radios'][0]['raw'])
        self.assertEqual((data['stations'][0]['hostname'], data['stations'][0]['address'],
                          data['stations'][0]['rssiDbm'], data['stations'][0]['txKbps']),
                         ('test-client', '192.0.2.2', -39, 65000))
        self.assertIn('AUTHENTICATED ASSOCIATED AUTHORIZED', data['stations'][0]['raw'])

    def test_security_preserves_occurrences_and_repolling_is_idempotent(self):
        event = 'Sat Nov 14 12:24:39 2026  [info] [LOGIN][http][Web] successed (192.0.2.2)'
        now = datetime(2026, 11, 14, 4, 30, tzinfo=timezone.utc)
        kst = timezone(timedelta(hours=9))
        rows = security_rows(f'{event}\n{event}\n', '192.0.2.1', now, kst)
        again = security_rows(f'{event}\n{event}\n', '192.0.2.1', now, kst)
        self.assertEqual(rows[0]['event_at'], '2026-11-14 03:24:39.000')
        self.assertNotEqual(rows[0]['event_id'], rows[1]['event_id'])
        self.assertEqual([x['event_id'] for x in rows], [x['event_id'] for x in again])

    def test_wireless_enrichment_uses_only_complete_unambiguous_arp_on_the_routers_link(self):
        arp = '''IP address       HW type     Flags       HW address            Mask     Device
192.0.2.1        0x1         0x2         02:00:00:00:00:01     *        lan0
192.0.2.17       0x1         0x2         02:00:00:00:00:17     *        lan0
192.0.2.18       0x1         0x0         02:00:00:00:00:18     *        lan0
192.0.2.19       0x1         0x2         02:00:00:00:00:19     *        other
192.0.2.20       0x1         0x2         02:00:00:00:00:20     *        lan0
192.0.2.21       0x1         0x2         02:00:00:00:00:20     *        lan0
192.0.2.22       0x1         0x2         02:00:00:00:00:01     *        lan0'''
        wireless = 'RADIO eth5\nSSID: "example"\n' + ''.join(
            f'STATION 02:00:00:00:00:{suffix}\n-39\n' for suffix in ('17', '18', '19', '20', '01'))
        leases = '1 02:00:00:00:00:17 192.0.2.40 expired-name *'
        observed = datetime(2026, 11, 27, 8, 0, tzinfo=timezone.utc)
        data = inventory_data({'wireless': (0, wireless), 'dhcp': (0, leases)},
                              router='192.0.2.1', arp=arp, observed=observed)
        stations = data['wireless']['stations']
        self.assertEqual((stations[0]['address'], stations[0]['addressSource'], stations[0]['hostname']),
                         ('192.0.2.17', 'arp', ''))
        self.assertEqual([station['address'] for station in stations[1:]], ['', '', '', ''])


if __name__ == '__main__':
    unittest.main()
