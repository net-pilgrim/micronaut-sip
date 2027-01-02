# Kubernetes Deployment Guide for Micronaut SIP Platform

This directory contains two Kustomize deployments for the **Micronaut SIP Platform**:

1. **Registered Microservices Demo (`k8s/demo/`)**: A Kamailio SIP Registrar & Edge Proxy (`sip-proxy`) onto which 5 isolated feature pods (**`sip-netann`**, **`sip-voiceai`**, **`sip-vxml`**, **`sip-mailbox`**, **`sip-sgw`**) register their AoRs over SIP `REGISTER` using the single `net-pilgrim/sip-app:0.1.3` image.
2. **Unified Standalone Deployment (`k8s/` + `k8s/sip-app/`)**: Single-deployment `sip-app` running all controllers together with `hostNetwork: true` for high-throughput RTP streaming.

## Directory Layout

```text
k8s/
├── namespace.yaml                  # Dedicated 'sip-system' namespace
├── kustomization.yaml              # Unified standalone sip-app Kustomization
├── sip-app/
│   ├── configmap.yaml              # Configuration properties for unified sip-app
│   ├── deployment.yaml             # hostNetwork Deployment with health/liveness probes & emptyDir volumes
│   └── service.yaml                # LoadBalancer for SIP/RTP (5060/10000..10010) & ClusterIP (sip-app-mgmt :8080/:1554)
└── demo/
    ├── kustomization.yaml          # Registered microservices fleet Kustomization
    ├── sip-proxy.yaml              # Kamailio Registrar/Proxy ConfigMap, Deployment & LoadBalancer Service (:5080)
    └── services.yaml               # Shared ConfigMap + 5 feature Deployments (netann, voiceai, vxml, mailbox, sgw)
```

---

## Architecture: Registered Microservices Fleet (`k8s/demo/`)

Each feature pod runs on standard Kubernetes pod networking (no `hostNetwork: true`, schedules cleanly on single-node kind/k3s/minikube as well as multi-node clusters), advertises its `status.podIP`, and registers its service AoRs with Kamailio via [`SipAutoRegistrar`](../micronaut-sip/src/main/java/net/pilgrim/sip/client/SipAutoRegistrar.java):

```mermaid
flowchart LR
    Client["SIP Client / UAC<br/>(Linphone / test-*.py)"] -->|SIP UDP/TCP :5080| Proxy["Kamailio Registrar & Proxy<br/>(sip-proxy :5080)"]
    NetAnn["sip-netann<br/>AoR: annc, conf"] -.->|REGISTER| Proxy
    VoiceAI["sip-voiceai<br/>AoR: ai, mrcp"] -.->|REGISTER| Proxy
    VXML["sip-vxml<br/>AoR: vxml, dialog"] -.->|REGISTER| Proxy
    Mailbox["sip-mailbox<br/>AoR: mailbox, manage, portal, greeting"] -.->|REGISTER| Proxy
    SGW["sip-sgw<br/>AoR: sgw, tcap, scp-call, in-service"] -.->|REGISTER| Proxy

    Proxy -->|INVITE / in-dialog| NetAnn
    Proxy -->|INVITE / in-dialog| VoiceAI
    Proxy -->|INVITE / in-dialog| VXML
    Proxy -->|INVITE / in-dialog| Mailbox
    Proxy -->|INVITE / INFO / BYE| SGW
```

| Deployment | Enabled Feature Flag | Registered SIP AoRs | Extra ClusterIP Ports |
| :--- | :--- | :--- | :--- |
| `sip-netann` | `NETANN_ENABLED=true` | `annc`, `conf` | `:8080` (health/metrics) |
| `sip-voiceai` | `VOICEAI_ENABLED=true`, `MRCP_SERVER_ENABLED=true` | `ai`, `mrcp` | `sip-voiceai-mrcp` (`:1554` MRCPv2, `:8080`) |
| `sip-vxml` | `NETANN_VXML_ENABLED=true`, `WEBRTC_ENABLED=true` | `vxml`, `dialog` | `sip-vxml-http` (`:8080` `/webrtc`) |
| `sip-mailbox` | `MAILBOX_ENABLED=true` | `mailbox`, `greeting`, `manage`, `portal` | `:8080` (`emptyDir` at `/tmp/mailbox`) |
| `sip-sgw` | `SGW_ENABLED=true` | `sgw`, `tcap`, `scp-call`, `in-service` | `:8080` (`302` redirects -> `sip-proxy:5080`) |

---

## 1. Build Container Images

Build the non-root (`UID 10001`, `libsctp1`-enabled) application image and Kamailio proxy image from the repository root:

```bash
# Build sip-app image (used by both unified k8s/ and all 5 pods in k8s/demo/)
docker build -f demo/app/Dockerfile -t net-pilgrim/sip-app:0.1.3 .

# Build Kamailio registrar/proxy image (used by k8s/demo/)
docker build -f demo/proxy/Dockerfile -t net-pilgrim/sip-proxy:0.1.3 demo/proxy
```

*(With `podman`, substitute `podman build`. If using `kind` or `minikube`, load the local images with `kind load docker-image net-pilgrim/sip-app:0.1.3 net-pilgrim/sip-proxy:0.1.3`.)*

---

## 2. Deploy Registered Microservices Demo (`k8s/demo/`)

```bash
kubectl apply -k k8s/demo/

# Verify all 6 pods are Running and Ready
kubectl get pods,svc -n sip-system

# Inspect active SIP REGISTER bindings inside Kamailio
kubectl exec -n sip-system deploy/sip-proxy -- kamcmd ul.dump
```

### Exercise Registered Services via Port-Forward / LoadBalancer

```bash
# Expose Kamailio TCP signaling locally
kubectl port-forward svc/sip-proxy 5080:5080 -n sip-system &

# Test NetAnn, VXML, VoiceAI, Mailbox, and SGW through the Kamailio registrar
python3 demo/test-call.py annc
python3 demo/test-call.py vxml
python3 demo/test-call.py ai
python3 demo/test-mailbox.py --transport tcp
python3 demo/test-sgw.py --port 5080 --transport tcp --camel

# Open WebRTC VXML UI
kubectl port-forward svc/sip-vxml-http 8083:8080 -n sip-system &
# Browse to http://localhost:8083/webrtc
```

---

## 3. Deploy Unified Standalone `sip-app` (`k8s/`)

For high-throughput single-app deployments with `hostNetwork: true` and direct dynamic RTP ports (`10000–20000`):

```bash
kubectl apply -k k8s/
kubectl get pods,svc -n sip-system
```

### Networking Notes (Unified `hostNetwork: true` Mode)
- **Signaling (`5060/UDP` & `5060/TCP`)**: The `sip-app` `LoadBalancer` Service configures `sessionAffinity: ClientIP` (`10800s`) so transactions and in-dialog requests stay pinned to the same pod (`sip-app-mgmt` is a `ClusterIP` management service on `:8080` and `:1554`).
- **Advertised IP**: Injected via Downward API (`status.hostIP`) into `SIP_SERVER_ADVERTISED_IP` for `Contact`, SDP `c=`/`o=`, and `BYE` `Via` headers.
- **Storage**: `emptyDir` volumes are mounted at `/tmp/mailbox` and `/tmp/media` for non-root UID `10001`. Swap for a `PersistentVolumeClaim` or S3/GCS Object Storage in production.
- **Probes**: `/health/liveness`, `/health/readiness`, `/health`, and `/prometheus` on `:8080`.

```bash
kubectl port-forward svc/sip-app-mgmt 8080:8080 -n sip-system &
curl -i http://localhost:8080/health
```

### Test Standalone Signaling via SIPp

```bash
sipp -sn uac -s 100 <EXTERNAL-IP>:5060 -m 10 -l 1
sipp -sn uac -s "annc;play=tone:440,1000" <EXTERNAL-IP>:5060 -m 1 -l 1
```
