#!/usr/bin/env bash
# On-device end-to-end test on an Android emulator. Installs the real debug APK, grants the VPN
# consent (appops), connects with each protocol through the TUN interface, sends traffic from the
# device shell and checks that it really arrived at the upstream server.
set -uo pipefail
W=/tmp/e2e
PKG=com.proxyflow.app.debug
CTL="$PKG/com.proxyflow.app.DebugControlActivity"
APK=$(ls dist/app-x86_64-debug.apk)
REPORT=e2e-android-report.txt
UUID=5783a3e7-e373-51cd-8642-c83782b807c5
: > $REPORT; pass=0; failn=0
log() { echo "$*" | tee -a $REPORT; }

adb wait-for-device
log "Device: $(adb shell getprop ro.product.model | tr -d '\r') · Android $(adb shell getprop ro.build.version.release | tr -d '\r') (API $(adb shell getprop ro.build.version.sdk | tr -d '\r'))"
adb install -r -g "$APK" > /dev/null || { log "FAIL install"; exit 1; }
adb install -r -g dist/probe-debug.apk > /dev/null || { log "FAIL install probe"; exit 1; }
adb shell appops set $PKG ACTIVATE_VPN allow
adb shell cmd deviceidle whitelist +$PKG > /dev/null 2>&1 || true
adb logcat -b crash -c

# Wait until logcat shows a final state. Prints the matching line.
wait_state() { # timeout
  local t=$1
  for _ in $(seq 1 $t); do
    local l
    l=$(adb logcat -d -s ProxyFlowState:I | grep -E "STATE (CONNECTED|ERROR|INVALID|CONTROL_ERROR)" | tail -1)
    [ -n "$l" ] && { echo "$l"; return; }
    sleep 1
  done
  echo "TIMEOUT"
}

disconnect() {
  adb shell am start -n $CTL --es cmd disconnect > /dev/null
  for _ in $(seq 1 15); do
    adb logcat -d -s ProxyFlowState:I | grep -q "STATE DISCONNECTED" && break; sleep 1
  done
  sleep 2
}

probe() { # one HTTP request from a separate, ordinary app (own UID) — like any app on the phone
  # Kill the probe app first: no pooled connection may survive from an earlier request.
  adb shell am force-stop com.proxyflow.probe
  adb logcat -d -s ProxyFlowProbe:I | grep -c PROBE > $W/probe_count
  adb shell am start -n com.proxyflow.probe/.ProbeActivity > /dev/null
  for _ in $(seq 1 25); do
    local n; n=$(adb logcat -d -s ProxyFlowProbe:I | grep -c PROBE)
    if [ "$n" -gt "$(cat $W/probe_count)" ]; then
      local l; l=$(adb logcat -d -s ProxyFlowProbe:I | grep PROBE | tail -1); echo "${l#*ProxyFlowProbe: }"; return
    fi
    sleep 1
  done
  echo "PROBE_TIMEOUT"
}

dump_diag() {
  {
    echo "--- app log ---"; adb logcat -d -s ProxyFlowLog:I ProxyFlowState:I ProxyFlowProbe:I | tail -30
    echo "--- crash ---"; adb logcat -d -b crash | grep -E "Abort message|signal [0-9]+|JNI|Exception|Caused by|at com.proxyflow" | head -15
    echo "--- upstream access log (last 12) ---"; tail -12 $W/access.log 2>/dev/null
    echo "--- device DNS/routing ---"; adb shell dumpsys connectivity 2>/dev/null | grep -iE "VPN.*(CONNECTED|DnsAddresses)|DnsAddresses" | head -4 | cut -c1-220
  } | tee -a $REPORT
}

ovpn_rx() { # bytes received by the OpenVPN server from the client (status-version 2)
  sudo awk -F, '$1=="CLIENT_LIST" {print $6; exit}' $W/status-$1.log 2>/dev/null || echo 0
}

run_case() { # name expect(ok|error:<text>) proof(xray|nat:<net>) kind(link|ovpn) value [user pass]
  local name=$1 expect=$2 proof=$3 kind=$4 value=$5 cuser=${6:-} cpass=${7:-}
  adb logcat -c
  : | sudo tee $W/access.log > /dev/null
  sudo iptables -Z FORWARD
  # Single-quote every value for the device shell ('&', '#', '?' in links are shell metacharacters there).
  local cmd="am start -n $CTL --es cmd connect --es $kind '$value'"
  [ -n "$cuser" ] && cmd="$cmd --es user '$cuser' --es pass '$cpass'"
  adb shell "$cmd" > /dev/null
  local st; st=$(wait_state 50)
  if [[ $expect == error:* ]]; then
    local want=${expect#error:}
    if echo "$st" | grep -q "STATE ERROR" && echo "$st" | grep -qi "$want"; then
      log "PASS $name — rejected as expected: ${st#*STATE ERROR }"; pass=$((pass+1))
    else log "FAIL $name — expected error '$want', got: $st"; dump_diag; failn=$((failn+1)); fi
    disconnect; return
  fi
  if ! echo "$st" | grep -q "STATE CONNECTED"; then
    log "FAIL $name — did not connect: $st"; dump_diag; failn=$((failn+1)); disconnect; return
  fi
  # Give ConnectivityService a moment to apply the VPN's routes/UID ranges.
  for _ in $(seq 1 10); do adb shell dumpsys connectivity 2>/dev/null | grep -q "VPN CONNECTED\|VPN.*CONNECTED" && break; sleep 1; done
  sleep 3
  local cap_pid=""
  if [[ $proof == ovpn:* ]]; then
    # Capture on the VPN server's tun interface: the request must arrive there, from the phone's tunnel IP.
    local ifc=$([ ${proof#ovpn:} = udp ] && echo tun10 || echo tun11)
    sudo timeout 40 tcpdump -lni $ifc 'tcp port 80 or port 53' > $W/cap.txt 2>/dev/null &
    cap_pid=$!; sleep 2
  fi
  local resp; resp=$(probe)
  if [ -n "$cap_pid" ]; then sleep 2; sudo pkill -f "tcpdump -lni" || true; wait $cap_pid 2>/dev/null; fi
  local ok_proof=no detail=""
  case $proof in
    xray) grep -q "www.gstatic.com:80" $W/access.log && ok_proof=yes; detail="upstream access log: $(grep -c accepted $W/access.log) connection(s)";;
    ovpn:*) local n80 n53
           n80=$(grep -c "\.80[: ]" $W/cap.txt || true); n53=$(grep -c "\.53[: ]" $W/cap.txt || true)
           [ "${n80:-0}" -gt 0 ] && ok_proof=yes
           detail="VPN server's tun saw ${n80:-0} HTTP and ${n53:-0} DNS packet(s) from the phone (e.g. $(head -1 $W/cap.txt | cut -c1-90))";;
  esac
  sleep 2
  local traffic; traffic=$(adb logcat -d -s ProxyFlowState:I | grep TRAFFIC | tail -1 | sed 's/.*TRAFFIC //')
  if [[ "$resp" == "PROBE 204" && $ok_proof == yes ]]; then
    log "PASS $name — test app got HTTP 204 through the tunnel; $detail; ProxyFlow counters: ${traffic:-none}"; pass=$((pass+1))
  else
    log "FAIL $name — response='$resp' proof=$ok_proof ($detail)"; dump_diag; failn=$((failn+1))
  fi
  [ "${KEEP:-0}" = 1 ] || disconnect
}

DIRECT=$(probe); log "Before connecting (no VPN): '$DIRECT'"
OVPN_UDP=$(base64 -w0 $W/client-udp.ovpn)
OVPN_TCP=$(base64 -w0 $W/client-tcp.ovpn)

run_case "HTTP proxy + auth"          ok xray link "http://huser:hpass@10.0.2.2:18080#ci-http"
run_case "SOCKS5 proxy + auth"        ok xray link "socks5://suser:spass@10.0.2.2:11080#ci-socks"
run_case "VLESS TCP"                  ok xray link "vless://$UUID@10.0.2.2:14443?type=tcp&security=none#ci-vless"
run_case "VLESS WebSocket"            ok xray link "vless://$UUID@10.0.2.2:14444?type=ws&path=%2Fws&security=none#ci-ws"
run_case "OpenVPN UDP + tls-crypt"    ok ovpn:udp ovpn "$OVPN_UDP"
run_case "OpenVPN TCP + user/pass"    ok ovpn:tcp ovpn "$OVPN_TCP" ovuser ovpass
run_case "HTTP wrong password"        error:authentication - link "http://huser:WRONG@10.0.2.2:18080#ci-bad"
run_case "SOCKS5 wrong password"      error:authentication - link "socks5://suser:WRONG@10.0.2.2:11080#ci-bad2"
run_case "Unreachable proxy"          error:reach - link "http://10.0.2.2:9#ci-dead"
run_case "VLESS wrong UUID"           "error:did not pass traffic" - link "vless://00000000-0000-4000-8000-000000000000@10.0.2.2:14443?type=tcp&security=none#ci-baduuid"
run_case "OpenVPN wrong password"     error:authentication - ovpn "$OVPN_TCP" ovuser WRONG

check() { # name yes|no detail
  if [ "$2" = yes ]; then log "PASS $1 — $3"; pass=$((pass+1)); else log "FAIL $1 — $3"; dump_diag; failn=$((failn+1)); fi
}
seen_gstatic() { grep -q "www.gstatic.com:80" $W/access.log && echo yes || echo no; }

probe_udp() { # one UDP request (NTP to time.google.com:123) from the separate test app
  adb shell am force-stop com.proxyflow.probe
  local before; before=$(adb logcat -d -s ProxyFlowProbe:I | grep -c UDP_PROBE)
  adb shell am start -n com.proxyflow.probe/.ProbeActivity --es mode udp > /dev/null
  for _ in $(seq 1 20); do
    if [ "$(adb logcat -d -s ProxyFlowProbe:I | grep -c UDP_PROBE)" -gt "$before" ]; then
      adb logcat -d -s ProxyFlowProbe:I | grep UDP_PROBE | tail -1 | sed 's/.*ProxyFlowProbe: //'; return
    fi
    sleep 1
  done
  echo "UDP_PROBE_TIMEOUT"
}
udp_seen() { grep -qE "udp:[^ ]+:123" $W/access.log && echo yes || echo no; }
udp_status() { adb logcat -d -s ProxyFlowLog:I | grep "UDP: " | tail -1 | sed 's/.*UDP: //'; }

# udp_case name link expect(ok|blocked) status-regex [proof: xray|none]
udp_case() {
  local name=$1 link=$2 expect=$3 want=$4 proof=${5:-xray}
  KEEP=1 run_case "$name — TCP" ok xray link "$link"
  local st; st=$(udp_status)
  : | sudo tee $W/access.log > /dev/null
  local r; r=$(probe_udp); sleep 2
  local seen; seen=$(udp_seen)
  local okk=no
  if [ "$expect" = ok ]; then
    [[ $r == "UDP_PROBE ok"* ]] && { [ "$proof" = none ] || [ "$seen" = yes ]; } && echo "$st" | grep -qiE "$want" && okk=yes
  else
    [[ $r != "UDP_PROBE ok"* && $seen == no ]] && echo "$st" | grep -qiE "$want" && okk=yes
  fi
  check "$name — UDP" $okk "app said: '$st'; test app: '$r'; UDP seen at the proxy server: $seen"
  disconnect
}

# profile_test name link expect-regex   (the "Test" button logic, run on the device)
profile_test() {
  adb logcat -c
  adb shell "am start -n $CTL --es cmd test --es link '$2'" > /dev/null
  local l=""
  for _ in $(seq 1 30); do l=$(adb logcat -d -s ProxyFlowState:I | grep "TEST " | tail -1); [ -n "$l" ] && break; sleep 1; done
  l=${l#*TEST }
  check "$1" $(echo "$l" | grep -qE "$3" && echo yes || echo no) "$l"
}

# ---- SOCKS5 + UDP ----
profile_test "Profile test: SOCKS5 UDP behind NAT (relay corrected)" "socks5://suser:spass@10.0.2.2:11080#t1" "error=null udp=fixed:[0-9]+"
profile_test "Profile test: SOCKS5 UDP standard relay"               "socks5://10.0.2.2:11082#t2" "error=null udp=ok:[0-9]+"
profile_test "Profile test: SOCKS5 server without UDP"               "socks5://10.0.2.2:11083#t3" "error=null udp=fail:.*does not support UDP"
udp_case "SOCKS5 + UDP, server behind NAT"        "socks5://suser:spass@10.0.2.2:11080#ci-udp-nat" ok "Relayed.*corrected"
udp_case "SOCKS5 + UDP, standard relay"           "socks5://10.0.2.2:11082#ci-udp"                 ok "Relayed by the SOCKS5 server"
udp_case "SOCKS5 server without UDP"              "socks5://10.0.2.2:11083#ci-noudp"               blocked "Blocked.*does not support UDP"
udp_case "SOCKS5 with UDP switched off (udp=0)"   "socks5://10.0.2.2:11082?udp=0#ci-udpoff"        blocked "Off for this profile"
udp_case "HTTP proxy: UDP blocked, no leak"       "http://huser:hpass@10.0.2.2:18080#ci-http-udp"  blocked "Blocked.*HTTP"
udp_case "VLESS carries UDP"                      "vless://$UUID@10.0.2.2:14443?type=tcp&security=none#ci-vless-udp" ok "Carried by VLESS"

# ---- TLS: HTTPS proxy and SOCKS5 over TLS (self-signed certificate, pinned) ----
PIN=$(cat $W/pin.txt); ZERO=$(printf '0%.0s' $(seq 1 64))
log "Server certificate SHA-256 (pinned by the client): $PIN"
run_case "HTTPS proxy (HTTP + TLS, pinned cert)" ok xray link "https://huser:hpass@10.0.2.2:18443?sni=proxy.test&pcs=$PIN#ci-https"
udp_case "SOCKS5 over TLS + UDP" "socks5://suser:spass@10.0.2.2:11443?security=tls&sni=proxy.test&pcs=$PIN#ci-socks-tls" ok "Relayed"
profile_test "Profile test: HTTPS proxy"            "https://huser:hpass@10.0.2.2:18443?sni=proxy.test&pcs=$PIN#t4" "tcp=[0-9]+ error=null"
profile_test "Profile test: SOCKS5 over TLS + UDP"  "socks5://suser:spass@10.0.2.2:11443?security=tls&sni=proxy.test&pcs=$PIN#t5" "error=null udp=(ok|fixed):[0-9]+"
run_case "HTTPS proxy, wrong pinned certificate"  "error:does not match the pinned" - link "https://huser:hpass@10.0.2.2:18443?sni=proxy.test&pcs=$ZERO#ci-badpin"
run_case "HTTPS proxy, self-signed without pin"   "error:TLS handshake failed" - link "https://huser:hpass@10.0.2.2:18443?sni=proxy.test#ci-nopin"
run_case "HTTPS proxy, wrong password"            "error:authentication" - link "https://huser:WRONG@10.0.2.2:18443?sni=proxy.test&pcs=$PIN#ci-https-badpw"
run_case "SOCKS5 over TLS, wrong password"        "error:authentication" - link "socks5://suser:WRONG@10.0.2.2:11443?security=tls&sni=proxy.test&pcs=$PIN#ci-stls-badpw"
run_case "TLS client on a plain proxy port"       "error:TLS" - link "https://huser:hpass@10.0.2.2:18080?sni=proxy.test&pcs=$PIN#ci-tls-mismatch"

# ---- Switching between Wi-Fi and mobile data while connected (VLESS) ----
KEEP=1 run_case "VLESS before network switch" ok xray link "vless://$UUID@10.0.2.2:14443?type=tcp&security=none#ci-switch"
adb shell svc wifi disable; sleep 10
: | sudo tee $W/access.log > /dev/null
r=$(probe); check "Wi-Fi off → mobile data" $([[ $r == "PROBE 204" && $(seen_gstatic) == yes ]] && echo yes || echo no) "probe='$r', proxied=$(seen_gstatic); $(adb logcat -d -s ProxyFlowLog:I | grep -E 'Network|Reconnected' | tail -2 | sed 's/.*ProxyFlowLog: //' | tr '\n' ' ')"
adb shell svc wifi enable; sleep 12
: | sudo tee $W/access.log > /dev/null
r=$(probe); check "Mobile data → Wi-Fi" $([[ $r == "PROBE 204" && $(seen_gstatic) == yes ]] && echo yes || echo no) "probe='$r', proxied=$(seen_gstatic)"
disconnect

# ---- Upstream outage and recovery (HTTP proxy) ----
KEEP=1 run_case "HTTP before upstream outage" ok xray link "http://huser:hpass@10.0.2.2:18080#ci-outage"
pkill -f "xray run -c upstream.json"; sleep 3
log "  (proxy server processes still running after kill: $(pgrep -fc 'xray run -c upstream.json' || true))"
r=$(probe); check "Proxy server down: no leak" $([[ $r != "PROBE 204" ]] && echo yes || echo no) "probe while the proxy server is down: '$r' (must fail, not bypass)"
(cd $W && setsid nohup ./xray run -c upstream.json < /dev/null > xray2.log 2>&1 &); sleep 4
: | sudo tee $W/access.log > /dev/null
r=$(probe); check "Proxy server back: traffic resumes" $([[ $r == "PROBE 204" && $(seen_gstatic) == yes ]] && echo yes || echo no) "probe='$r', proxied=$(seen_gstatic)"
disconnect
r=$(probe); check "Disconnect restores direct Internet" $([[ $r == "PROBE 204" ]] && echo yes || echo no) "probe after disconnect: '$r'"

# ---- OpenVPN server restart: kill switch + automatic reconnect ----
KEEP=1 run_case "OpenVPN before server restart" ok ovpn:tcp ovpn "$OVPN_TCP" ovuser ovpass
adb logcat -c
sudo pkill -f "server-tcp.conf"; sleep 4
r=$(probe); check "OpenVPN server down: kill switch (no leak)" $([[ $r != "PROBE 204" ]] && echo yes || echo no) "probe while the VPN server is down: '$r'"
sudo openvpn --config $W/server-tcp.conf --daemon --log $W/server-tcp2.log
ok=no
for _ in $(seq 1 60); do adb logcat -d -s ProxyFlowState:I | grep -q "STATE CONNECTED" && { ok=yes; break; }; sleep 1; done
states=$(adb logcat -d -s ProxyFlowState:I | grep STATE | sed 's/.*STATE //' | cut -c1-40 | uniq | tr '\n' '>')
check "OpenVPN auto-reconnect after server restart" $ok "states: $states"
sleep 3; r=$(probe); check "OpenVPN traffic after reconnect" $([[ $r == "PROBE 204" ]] && echo yes || echo no) "probe='$r'"
disconnect

pkill -f "xray run -c upstream.json" || true
log "== Result: $pass passed, $failn failed =="
[ "$failn" -eq 0 ]
