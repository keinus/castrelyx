import { describe, expect, it } from "vitest";
import {
  decodeConfig,
  definition,
  fieldTab,
  hydrate,
  newAdapter,
  serialize,
  setPath,
  validate,
} from "./adapters";
import { TYPE_DEFS } from "./adapter-definitions";
import type { Adapter } from "./types";

describe("shared adapter form model", () => {
  it("defaults to automatic discovery without OIDs and preserves legacy manual inputs", () => {
    const draft = newAdapter("input", "SnmpInputAdapter", "sample");
    draft.configParams.oids = [];
    expect(draft.configParams.collectionMode).toBe("auto");
    expect(draft.configParams.profile).toBe("standard");
    expect(validate(draft, "input")).toEqual({});
    draft.configParams.collectionMode = "manual";
    expect(validate(draft, "input")["configParams.oids"]).toBeTruthy();
    const legacy = hydrate(
      {
        type: "snmp",
        messagetype: "sample",
        enabled: false,
        configParams: JSON.stringify({
          targets: [{ host: "192.0.2.10" }],
          oids: ["1.3.6.1.2.1.1.5.0"],
          custom: true,
        }),
      },
      "input",
    );
    expect(legacy.configParams.collectionMode).toBe("manual");
    expect(JSON.parse(serialize(legacy).configParams).custom).toBe(true);
    expect(validate(legacy, "input")).toEqual({});
  });
  it.each([
    ["input", "tcp", "TcpInputAdapter", "port"],
    ["input", "snmp_notification", "SnmpNotificationInputAdapter", "configParams.users"],
    ["input", "tls_rabbitmq", "TlsRabbitMqInputAdapter", "configParams.queue"],
    ["output", "tcp", "TcpOutputAdapter", "port"],
    ["output", "rabbitmq", "RabbitMQAdapter", "rmqPort"],
  ] as const)(
    "edits %s alias %s through its canonical attribute form",
    (stage, alias, canonical, field) => {
      const stored: Adapter = {
        id: 1,
        type: alias,
        messagetype: "sample",
        enabled: false,
        configParams: '{"customOption":false}',
      };
      const draft = hydrate(stored, stage);
      expect(
        definition(stage, alias)?.fields.some((item) => item.path === field),
      ).toBe(true);
      expect(draft.type).toBe(canonical);
      expect(JSON.parse(serialize(draft).configParams).customOption).toBe(
        false,
      );
      expect(stored.type).toBe(alias);
    },
  );
  it("round-trips nested attributes, false, zero, secrets and unknown options without changing the API contract", () => {
    const saved: Adapter = {
      id: 2,
      version: 4,
      createdAt: "yesterday",
      type: "ClickHouseOutputAdapter",
      messagetype: "agent",
      enabled: false,
      configParams: JSON.stringify({
        endpointUrl: "http://localhost:8123",
        autoCreateSchema: false,
        custom: { retries: 0, enabled: false },
        passwordEnv: "QA_PASSWORD",
      }),
    };
    const draft = hydrate(saved, "output");
    const changed = setPath(draft, "configParams.batchSize", 250) as Adapter;
    const payload = serialize(changed);
    expect(payload.id).toBeUndefined();
    expect(payload.createdAt).toBeUndefined();
    expect(payload.version).toBe(4);
    expect(typeof payload.configParams).toBe("string");
    expect(JSON.parse(payload.configParams)).toMatchObject({
      batchSize: 250,
      autoCreateSchema: false,
      custom: { retries: 0, enabled: false },
      passwordEnv: "QA_PASSWORD",
    });
    expect(JSON.parse(saved.configParams).batchSize).toBeUndefined();
  });
  it("does not silently replace malformed or non-object saved configuration", () => {
    for (const value of ["{broken", "[1,2]", "null", "12"])
      expect(() => decodeConfig(value)).toThrow();
    expect(decodeConfig(null)).toEqual({});
  });
  it("rejects prototype paths", () => {
    expect(() => setPath({}, "__proto__.polluted", true)).toThrow();
    expect(({} as any).polluted).toBeUndefined();
  });
  it("validates required fields and integer ranges in every canonical adapter form", () => {
    for (const stage of ["input", "parser", "transform", "output"] as const)
      for (const definition of TYPE_DEFS[stage]) {
        const draft = newAdapter(stage, definition.type, "sample");
        for (const field of definition.fields.filter(
          (field) => field.required && field.default === undefined,
        ))
          expect(
            validate(draft, stage)[field.path],
            `${definition.type}.${field.path}`,
          ).toBeTruthy();
      }
    const tcp = newAdapter("input", "TcpInputAdapter", "sample");
    for (const port of [0, -1, 65536, 12.5])
      expect(validate({ ...tcp, port }, "input").port).toBeTruthy();
    expect(validate({ ...tcp, port: 6514 }, "input")).toEqual({});
  });
  it("accepts TLS password or env and requires a trust store for client authentication", () => {
    let tcp = newAdapter("input", "TlsTcpInputAdapter", "sample");
    tcp.port = 6514;
    tcp.configParams.keyStorePath = "server.p12";
    expect(
      validate(tcp, "input")["configParams.keyStorePasswordEnv"],
    ).toBeTruthy();
    tcp.configParams.keyStorePasswordEnv = "KEY_PASSWORD";
    expect(validate(tcp, "input")).toEqual({});
    tcp.configParams.clientAuth = "need";
    expect(validate(tcp, "input")["configParams.trustStorePath"]).toBeTruthy();
  });
  it("validates SNMP repeatable target and OID entries", () => {
    const snmp = newAdapter("input", "SnmpInputAdapter", "sample");
    snmp.configParams.targets = [{ host: "", port: 70000 }];
    snmp.configParams.oids = [{ name: "uptime", oid: "" }];
    expect(validate(snmp, "input")).toMatchObject({
      "configParams.targets": expect.any(String),
      "configParams.oids": expect.any(String),
    });
  });
  it("validates notification access and preserves engine-scoped v3 users", () => {
    const draft = newAdapter("input", "SnmpNotificationInputAdapter", "notifications");
    expect(validate(draft, "input")["configParams.users"]).toBeTruthy();
    draft.configParams.users = [{ securityName: "receiver", engineId: "8000000001", authPassphraseEnv: "AUTH", privPassphraseEnv: "PRIV" }];
    expect(validate(draft, "input")).toEqual({});
    expect(JSON.parse(serialize(draft).configParams).users[0].engineId).toBe("8000000001");
  });
  it("places mTLS credentials and capacity fields on dedicated tabs", () => {
    const mtls = TYPE_DEFS.input.find(
      (d) => d.type === "TcpMtlsGzipInputAdapter",
    )!;
    expect(
      fieldTab(
        mtls.fields.find((f) => f.path === "configParams.keyStorePath")!,
      ),
    ).toBe("mtls");
    expect(fieldTab(mtls.fields.find((f) => f.path === "workerThreads")!)).toBe(
      "capacity",
    );
    expect(fieldTab(mtls.fields.find((f) => f.path === "port")!)).toBe(
      "connection",
    );
  });
});
