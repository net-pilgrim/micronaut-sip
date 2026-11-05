# Seagull Simulator as an SCP (Service Control Point)

This directory contains Seagull configurations and scenarios for running Seagull as an **SCP (Service Control Point)** simulating CAMEL / INAP call routing with the Signalling Gateway (`sip-app`).

Supported protocols:
1. **TCAP over SIP** (port `5080`)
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
  seagull -conf conf-sip.xml -scen scenario-scp-sip.xml -llevel ET
```

### B. M3UA (SIGTRAN) Mode
```bash
docker run --rm -it \
  --net=host \
  -v $(pwd)/demo/seagull:/opt/seagull/scenario:ro \
  -w /opt/seagull/scenario \
  ghcr.io/net-pilgrim/seagull:sha-32b08b9 \
  seagull -conf conf-m3ua.xml -dico dictionary-m3ua.xml -scen scenario-scp-m3ua.xml -llevel ET
```

---

## 2. Testing against the Signalling Gateway

Use the test script `demo/test-scp.py`:

```bash
# Test TCAP over SIP to Seagull SCP
python3 demo/test-scp.py --mode sip --scp-port 5080

# Test M3UA SIGTRAN to Seagull SCP
python3 demo/test-scp.py --mode m3ua --m3ua-port 2905
```
