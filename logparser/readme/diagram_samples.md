# Diagram Samples

이 파일은 Logparser 문서 화면에서 Mermaid와 StarUML/PlantUML류 다이어그램 렌더링을 확인하기 위한 샘플입니다. 다이어그램 내용은 현재 구현된 pipeline, input/output adapter, Castrelyx agent ingest 경로를 기준으로 합니다.

## Mermaid: Runtime Pipeline

```mermaid
flowchart LR
  subgraph Inputs["Input adapters"]
    File["FileInputAdapter"]
    Tcp["TcpInputAdapter"]
    TlsTcp["TlsTcpInputAdapter"]
    Http["HttpInputAdapter"]
    Https["HttpsInputAdapter"]
    KafkaIn["KafkaInputAdapter"]
    Snmp["SnmpInputAdapter: WALK / GETBULK discovery + GET"]
    Notifications["SnmpNotificationInputAdapter: Trap / Inform"]
    Rabbit["RabbitMqInputAdapter"]
    TlsRabbit["TlsRabbitMqInputAdapter"]
    Agent["TcpMtlsGzipInputAdapter"]
  end

  Inputs --> MessageDispatcher["MessageDispatcher"]
  MessageDispatcher --> ProcessingDispatcher["ProcessingDispatcher"]
  ProcessingDispatcher --> Parser["Parser\nJson/Grok/Regex/RFC3164/RFC5424/HTTP"]
  Parser --> Transform["Transform\nFilter/AddProperty/RemoveProperty"]
  Transform --> Structure["StructuredTransformService"]

  Structure --> Console["ConsoleOutputAdapter"]
  Structure --> TcpOut["TcpOutputAdapter"]
  Structure --> HttpOut["HttpOutputAdapter"]
  Structure --> KafkaOut["KafkaOutputAdapter"]
  Structure --> OpenSearch["OpenSearchOutputAdapter"]
  Structure --> RabbitOut["RabbitMQAdapter"]
  Structure --> MariaDb["MariaDbOutputAdapter"]
  Structure --> ClickHouse["ClickHouseOutputAdapter"]

  ProcessingDispatcher -. broadcast .-> LiveTail["LiveTailService\n/ws/tail"]
```

## Mermaid: TLS Input Choices

```mermaid
flowchart TB
  Client["External sender"] --> TcpTls["TlsTcpInputAdapter\nnewline TCP over TLS"]
  Webhook["Webhook sender"] --> Https["HttpsInputAdapter\nHTTP request over TLS"]
  RabbitBroker["RabbitMQ broker"] --> TlsRabbit["TlsRabbitMqInputAdapter\nAMQP over TLS"]
  Agent["Castrelyx agent"] --> MtlsGzip["TcpMtlsGzipInputAdapter\nmTLS + framed gzip JSON"]

  TcpTls --> CommonTls["TlsConfigSupport\nserver socket"]
  Https --> CommonTls
  TlsRabbit --> ClientTls["TlsConfigSupport\nclient SSLContext"]
  MtlsGzip --> Dedicated["Dedicated mTLS server\nCN == source_id"]
```

## Mermaid: Castrelyx Agent Event Storage

```mermaid
sequenceDiagram
  participant Agent as Castrelyx Agent
  participant Input as TcpMtlsGzipInputAdapter
  participant Dispatcher as ProcessingDispatcher
  participant Db as MariaDbOutputAdapter
  participant Ch as ClickHouseOutputAdapter
  participant Tail as LiveTailService

  Agent->>Input: TLS handshake with client certificate
  Agent->>Input: [frame length][gzip JSON batch]
  Input->>Input: verify certificate CN equals batch source_id
  Input->>Dispatcher: LogEvent per batch item
  Dispatcher->>Tail: WebSocket broadcast
  Dispatcher->>Db: batch insert event_json + indexed columns
  Dispatcher->>Ch: JSONEachRow insert event_json + indexed columns
```

## PlantUML/Class Diagram Sample

```plantuml
@startuml
interface InputAdapter
interface OutputAdapter

class TlsConfigSupport
class TlsTcpInputAdapter
class HttpsInputAdapter
class RabbitMqInputAdapter
class TlsRabbitMqInputAdapter
class TcpMtlsGzipInputAdapter
class MariaDbOutputAdapter
class ClickHouseOutputAdapter

InputAdapter <|.. TlsTcpInputAdapter
InputAdapter <|.. HttpsInputAdapter
InputAdapter <|.. RabbitMqInputAdapter
RabbitMqInputAdapter <|-- TlsRabbitMqInputAdapter
InputAdapter <|.. TcpMtlsGzipInputAdapter

TlsTcpInputAdapter --> TlsConfigSupport
HttpsInputAdapter --> TlsConfigSupport
RabbitMqInputAdapter --> TlsConfigSupport : TLS client context

OutputAdapter <|.. MariaDbOutputAdapter
OutputAdapter <|.. ClickHouseOutputAdapter
@enduml
```

## Mermaid: Schema Mapping Template Lifecycle

```mermaid
sequenceDiagram
  participant UI as Schema Map UI
  participant API as StructuredTransformController
  participant Service as MappingTemplateService
  participant Repo as MappingTemplateRepository
  participant MappingRepo as MappingRepository
  participant Runtime as StructuredTransformService

  UI->>API: POST /api/v1/structure/templates
  API->>Service: create(template)
  Service->>Repo: save(config_json)
  Repo-->>UI: MappingTemplate

  UI->>API: POST /api/v1/structure/templates/{id}/apply?messageType=target
  API->>Service: apply(id, target)
  Service->>Repo: findById(id)
  Service->>MappingRepo: save(config with target messageType)
  Service->>Runtime: invalidateCache(target)
  Service-->>UI: applied MappingConfiguration
```

## Mermaid: Schema Mapping Template Storage

```mermaid
flowchart LR
  Template["mapping_templates\nid/name/description/source_message_type/config_json"] --> Service["MappingTemplateService"]
  Service --> Apply["apply(templateId, messageType)"]
  Apply --> Mapping["mapping_configurations\nmessage_type/config_json"]
  Apply --> Cache["StructuredTransformService\ninvalidateCache(messageType)"]
  Mapping --> Runtime["Runtime structured mapping"]
```

## Mermaid: SNMP Notification Intake

SNMP Poller는 MIB 없이 표준 프로필을 자동 구성합니다. 탐색 목록은 장비별 런타임 캐시이며 입력 DB의 명시적 OID 목록을 덮어쓰지 않습니다.

```mermaid
flowchart LR
  Target["IP + credentials"] --> Profile["Standard / network / system profile"]
  Profile --> Walk["v1 GETNEXT / v2c,v3 GETBULK WALK"]
  Walk --> Cache["Per-target supported OIDs + instance indexes"]
  Cache --> Get["Bounded batched GET polling"]
  Get --> Event["metrics + discovery interfaces / warnings"]
  Cache --> Refresh["Periodic rediscovery / missing instance"]
  Refresh --> Walk
```

선택 기능인 MIB 가져오기 흐름은 다음과 같습니다. Trap/Inform 수신과 별개의 설정 보조 기능입니다.

```mermaid
flowchart LR
  MIB["MIB + IMPORTS files"] --> Parse["SMI parse / OID resolution"]
  Parse --> Select["Readable objects + instance suffix"]
  Select --> OIDs["Input OID draft"]
  Select --> Template["Structured transform template"]
  OIDs --> Save["Save input"]
  Template --> Apply["Schema Mapping: Apply template"]
```

```mermaid
flowchart LR
  Device["Device"] -->|"Trap / Inform"| Receiver["SNMPv3 USM / community validation"]
  Receiver --> Queue["Bounded memory queue"]
  Queue -->|"Inform: ACK after enqueue"| Device
  Queue --> LogEvent --> JsonParser --> Output
  Engine["Persistent engine ID / boots"] -.-> Receiver
```

Inform ACK confirms memory queue acceptance. Events and deduplication history are not persisted.


## Security Router TLS pipeline

TLS 6514 → RFC5424SyslogParser → JsonParser(sourceField=syslog_MESSAGE) → router 정규화 → ClickHouse → 자산 로그. 초기 input/output은 비활성입니다.

TCP/TLS `configParams.framing`은 `line`(기본) 또는 `octet-counted`, `maxFrameBytes`는 1024..2097152(기본 2097152)입니다. `security-router` 입력은 TLS `clientAuth=need`, 절대 경로 `inboxDirectory`, 인증서 CN별 `clientSourceBindings: {CN: {sourceId, assetUid}}` 등록이 필요합니다. 원문·오류·재처리 및 설정 예제는 [security-router.md](security-router.md)를 참고하세요.

### 입력 종류와 무관한 structured telemetry

```mermaid
flowchart LR
  Inputs["SNMP / Agent / other inputs"] --> Parse["Parser / Transform"]
  Parse --> Structured["Structured mapping + telemetry normalization"]
  Bindings["Persistent Manager asset bindings"] --> Structured
  Structured --> Shared["telemetry.metrics / states / events"]
  Shared --> Outputs["Console / HTTP / ClickHouse outputs"]
  Outputs --> Tables["Shared canonical tables"]
```

OID 단위 변환·CPU 계산·공통 labels 생성은 structured 단계의 책임입니다. ClickHouse 출력은 정규화된 레코드의 배치 저장·재시도만 수행합니다. Manager 조회는 과거 주소 UID를 기존 자산으로 연결하고, 수집원별 변화율 계산 후 대표 수집원을 선택합니다.
# ASUS Syslog 경로

`TUF-AX5400 → UdpInputAdapter (송신 IP 제한) → RFC3164SyslogParser (format=asuswrt) → structured SYSLOG → ClickHouse → Manager 자산 로그`.
상세 설정은 [ASUS Syslog 운영 안내](asus-syslog.md)를 참고합니다.
