# ASUS 공유기 Syslog 수집

수집 경로: `ASUS → UDP 514 → Logparser → ClickHouse raw + manager_events → Manager 자산 로그`.

1. Manager에서 관리 IP가 공유기 LAN IP인 ROUTER 자산을 등록한다. 같은 IP의 자산이 여러 개이면 자동 연결하지 않으므로 중복을 먼저 정리한다.
2. `POST /api/assets/{id}/syslog-source`에 `{"sourceId":"192.168.50.1"}`을 보내 송신 원천을 연결한다. Logparser의 asset-bindings에 관리 IP와 asset UID가 동기화되었는지 확인한다.
3. 별도 message type `asus-syslog`를 사용해 다음 입력·파서·출력을 연결한다. 출력을 먼저 활성화하고 입력을 마지막에 활성화한다. 기존 `security-router` 규격과 혼용하지 않는다.

입력:
```json
{"type":"UdpInputAdapter","messagetype":"asus-syslog","host":"0.0.0.0","port":514,"enabled":true,"configParams":"{\"allowedHosts\":[\"192.168.50.1\"]}"}
```

파서:
```json
{"type":"RFC3164SyslogParser","messagetype":"asus-syslog","param":"{\"format\":\"asuswrt\",\"hostname\":\"TUF-AX5400\"}","priority":10,"enabled":true}
```

ClickHouse 출력의 `configParams`:
```json
{"endpointUrl":"http://clickhouse:8123","database":"castrelyx","usernameEnv":"CLICKHOUSE_USER","passwordEnv":"CLICKHOUSE_PASSWORD","tableName":"castrelyx_asus_syslog_events","autoCreateSchema":true,"writeTelemetryTables":true,"batchSize":100,"flushIntervalMs":1000}
```

4. Docker Compose의 `ASUS_SYSLOG_BIND_IP`를 실제 배포 서버의 LAN IP(`192.168.50.21`)로 지정한다. 기본값은 `127.0.0.1`이므로 LAN 수집 시 변경이 필요하다. 배포 구성의 `"192.168.50.21:514:514/udp"`처럼 직접 지정할 수도 있다. 서버 방화벽을 확인한다.
5. ASUS의 System Log → General Log에서 Remote Log Server=`192.168.50.21`, Remote Log Server Port=`514`를 적용한다.
6. `GET /api/assets/by-uid/{assetUid}/logs?family=syslog`와 ClickHouse의 `manager_events`에서 source_type=`SYSLOG`, source_id=`192.168.50.1`을 확인한다. 원문은 별도 raw 테이블과 canonical event_json.raw에 보존한다.

ASUS 모드는 hostname 없는 BusyBox 형식과 공백이 있는 tag를 처리한다. hostname은 정확히 일치할 때만 제거하며 나머지 메시지를 손실 없이 보존한다. 모르는 형식도 parse_status=`unparsed`로 저장한다. 장비 시각은 연도/시간대가 없거나 NTP 동기화 전일 수 있어 조회 시각은 수신 시각을 사용한다. UDP 수집은 인증·암호화·전달 확인·재전송을 제공하지 않는다. 수신 허용 IP를 제한해도 IP 위조를 방지하지는 않는다.

검증할 때 공유기에서 실제 수신한 로그와 시험 송신을 구분한다. 합성 시험에는 고유한 `CASTRELYX_SYSLOG_TEST` 표식을 넣는다. 서버의 재시작이나 공유기 WAN/무선 재설정으로 시험 이벤트를 만들지 않는다.
