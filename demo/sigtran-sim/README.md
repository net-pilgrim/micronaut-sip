# sigtran-sim

YAML-driven SIGTRAN (M3UA / SCCP / TCAP / INAP-CAMEL) simulator built on `micronaut-sgw` codecs, Picocli, and Jackson YAML records. Supports **server (SCP)** and **client (SSP)** roles with concurrent TCAP dialogue multiplexing over native **SCTP** and **TCP**—no hex dumps or fixed byte offsets.

## Build

```bash
./gradlew :sigtran-sim:shadowJar
```

## CLI Usage

```bash
# Run as an SCP server over native SCTP (replaces Seagull on port 2905)
java -jar demo/sigtran-sim/build/libs/sigtran-sim-0.1.3-all.jar demo/sigtran-sim/scenarios/scp-connect.yaml

# Run as an SSP client with 4 concurrent dialogues for 20 iterations
java -jar demo/sigtran-sim/build/libs/sigtran-sim-0.1.3-all.jar demo/sigtran-sim/scenarios/ssp-initialdp-client.yaml \
  --repeat 20 --concurrency 4

# Override transport/host/port via flags
java -jar demo/sigtran-sim/build/libs/sigtran-sim-0.1.3-all.jar demo/sigtran-sim/scenarios/scp-play-announcement.yaml \
  --transport tcp --port 2906 --repeat 1
```

## YAML Scenario Format

- Top-level: `name`, `role` (`server` | `client`), `transport` (`sctp` | `tcp`), `host`, `port`, `repeat` (`0` = unlimited for server), `concurrency` (client in-flight dialogues, default `1`), `timeoutMs`
- `m3ua`: `opc`, `dpc`, `si`, `ni`, `callingSsn`, `calledSsn`, `autoHandshake` (default `true`), `autoBeat` (default `true`; echoes RFC 4666 Heartbeat Data)
- `init` (optional): explicit handshake steps (overrides `autoHandshake`)
- `traffic`: ordered list of `send`, `receive`, or `delay` steps (unknown YAML keys are rejected)
  - Built-in variables: `${seq}` (`1`, `2`, …), `${seqHex8}` (`00000001`, `00000002`, …)
  - `component` supports structured `params` plus optional `berHex` / `berBase64` for custom operations
  - `store` / `expect` paths: `m3ua.{type,opc,dpc,si,ni}`, `sccp.{callingSsn,calledSsn}`, `tcap.{type,otid,dtid,applicationContext,abortReason,abortSource}`, `component.<idx>.{type,invokeId,operation,errorCode,berHex,params.<key>}`

> Native SCTP requires Linux kernel SCTP support and `libsctp.so.1` (`lksctp-tools` / `libsctp1`).
