# Seagull Simulator as an SCP (Service Control Point)

This directory contains Seagull configurations and scenarios for running Seagull as an **SCP (Service Control Point)** simulating CAMEL / INAP call routing with the Signalling Gateway (`sip-app`).

Supported protocols:
1. **TCAP over SIP** (port `5090`)
2. **M3UA / SS7 SIGTRAN** (port `2905`)

---

## 1. Running with Docker / Compose

Using the pre-built image `ghcr.io/net-pilgrim/seagull:sha-32b08b9`:

### A. TCAP over SIP Mode
```bash
docker run --rm -it \
  --net=host \
  -v $(pwd)/demo/seagull:/opt/seagull/scenario:ro \
  -w /opt/seagull/scenario \
  ghcr.io/net-pilgrim/seagull:sha-32b08b9 \
  -conf conf-sip.xml -scen scenario-scp-sip.xml -llevel ET
```

### B. M3UA over Native SCTP (SIGTRAN) Mode
```bash
# Connect scenario (CAMEL InitialDP -> Connect +33140001234)
docker run --rm -it \
  --net=host \
  -v $(pwd)/demo/seagull:/opt/seagull/scenario:ro \
  -w /opt/seagull/scenario \
  ghcr.io/net-pilgrim/seagull:sha-32b08b9 \
  -conf conf-m3ua.xml -dico dictionary-m3ua.xml -scen scenario-scp-m3ua.xml -llevel ET

# Or PlayAnnouncement scenario (CAMEL InitialDP -> PlayAnnouncement messageId=101)
# replace scenario-scp-m3ua.xml with scenario-scp-pa-m3ua.xml
```

Or with Docker Compose (starts `sip-app` wired to Seagull over native SCTP):
```bash
SGW_SCP_ENABLED=true SGW_SCP_PROTOCOL=M3UA SGW_SCP_M3UA_TRANSPORT=SCTP \
  docker compose -f demo/docker-compose.yml --profile m3ua up --build
```

---

## 2. Testing against the Signalling Gateway

Use the test script `demo/test-scp.py`:

```bash
# Test TCAP over SIP to Seagull SCP
python3 demo/test-scp.py --mode sip --scp-port 5090

# Test M3UA over native SCTP directly against Seagull SCP
python3 demo/test-scp.py --mode m3ua --m3ua-port 2905 --m3ua-transport sctp
```
