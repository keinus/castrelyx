set -f
emit() { printf '@@ %s\n' $1; shift; $@; printf '\n@@exit %s\n' $?; }
first_file() { for f do if [ -r $f ]; then cat $f; return; fi; done; return 1; }
wireless() { for band in 0 1 2; do for iface in $(nvram get wl${band}_ifname) $(nvram get wl${band}_vifs); do case $iface in ''|*[!a-zA-Z0-9_.-]*|[-.]*) continue;; esac; printf '\nRADIO %s\n' $iface; wl -i $iface status 2>/dev/null || continue; wl -i $iface assoclist 2>/dev/null | while read -r tag mac extra; do [ $tag = assoclist ] || continue; case $mac in ''|*[!a-fA-F0-9:]*) continue;; esac; printf '\nSTATION %s\n' $mac; wl -i $iface rssi $mac 2>/dev/null; wl -i $iface sta_info $mac 2>/dev/null; done; done; done; }
connections() { first_file /proc/net/nf_conntrack /proc/net/ip_conntrack || conntrack -L -o extended 2>/dev/null; }
emit wireless wireless
emit dhcp first_file /var/lib/misc/dnsmasq.leases /tmp/dnsmasq.leases
emit ipv6_mode nvram get ipv6_service
emit ipv6_addresses ip -6 addr show
emit ipv6_routes ip -6 route show table all
emit ipv6_neighbors ip -6 neigh show
emit routes ip -4 route show table all
emit route_rules ip -4 rule show
emit forwarding_enabled nvram get vts_enable_x
emit forwarding_config nvram get vts_rulelist
emit forwarding_active iptables -t nat -S
emit connections connections
emit security first_file /jffs/security_recored.log /tmp/security_recored.log /tmp/security_log /jffs/security_log
