#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
cd "$REPO_ROOT"

TARGET="${1:-native}"
SIPP_BIN="${SIPP_BIN:-sipp}"
SIP_HOST="${SIP_HOST:-127.0.0.1}"
SIP_PORT="${SIP_PORT:-5080}"
MGMT_PORT="${MGMT_PORT:-8080}"
RTP_PORT_START="${SIP_RTP_PORT_RANGE_START:-10000}"
RTP_PORT_END="${SIP_RTP_PORT_RANGE_END:-20000}"

echo "=== Preparing 1-Hour Performance Test (Target: $TARGET) ==="
ulimit -n 65535
echo "File descriptor limit: $(ulimit -n)"

# Ensure clean logs directory
mkdir -p perf
rm -f perf/perf_metrics.csv perf/sipp_stats.csv perf/sipp_errors.log perf/sipp_screen.log perf/netann.log perf/sipp_out.log

export LOG_LEVEL="${LOG_LEVEL:-WARN}"
export SIP_SERVER_UDP_PORT="$SIP_PORT"
export SIP_SERVER_TCP_PORT="$SIP_PORT"
export SIP_RTP_PORT_RANGE_START="$RTP_PORT_START"
export SIP_RTP_PORT_RANGE_END="$RTP_PORT_END"

if [ "$TARGET" = "native" ]; then
    echo "=== Starting SIP Server (GraalVM Native Image) ==="
    if [ ! -f "demo/sip-app/build/native/nativeCompile/sip-app" ]; then
        echo "Error: Native executable demo/sip-app/build/native/nativeCompile/sip-app not found!"
        exit 1
    fi
    ./demo/sip-app/build/native/nativeCompile/sip-app > perf/netann.log 2>&1 &
    SERVER_PID=$!
elif [ "$TARGET" = "jvm" ]; then
    echo "=== Starting SIP Server (JVM) ==="
    if [ -n "${JAVA_HOME:-}" ]; then
        export PATH="$JAVA_HOME/bin:$PATH"
    fi
    export JAVA_OPTS="${JAVA_OPTS:--Xms1g -Xmx4g}"
    demo/sip-app/build/install/sip-app/bin/sip-app > perf/netann.log 2>&1 &
    SERVER_PID=$!
else
    echo "Unknown target: $TARGET. Use 'native' or 'jvm'."
    exit 1
fi

echo "NetAnn server started with PID: $SERVER_PID"

# Wait for server to be healthy
echo "Waiting for NetAnn server to initialize..."
for i in {1..30}; do
    if curl -s "http://${SIP_HOST}:${MGMT_PORT}/health" | grep -q '"status":"UP"'; then
        echo "NetAnn server is UP and healthy!"
        break
    fi
    sleep 1
done

if ! curl -s "http://${SIP_HOST}:${MGMT_PORT}/health" | grep -q '"status":"UP"'; then
    echo "ERROR: NetAnn server failed to start!"
    kill -9 $SERVER_PID 2>/dev/null || true
    cat perf/netann.log
    exit 1
fi

echo "=== Launching SIPp Load Generator ==="
echo "Target: 50 cps, 2.0s duration, ~100 concurrent calls, 180,000 calls (1 hour)"

# Launch SIPp in background
"$SIPP_BIN" "${SIP_HOST}:${SIP_PORT}" \
    -sf perf/uac_annc_server_bye.xml \
    -r 50 \
    -l 130 \
    -m 180000 \
    -timeout 3610s \
    -trace_stat -stf perf/sipp_stats.csv -fd 10s \
    -trace_err -error_file perf/sipp_errors.log \
    -trace_screen -screen_file perf/sipp_screen.log \
    -trace_rtt \
    -max_socket 65535 \
    > perf/sipp_out.log 2>&1 &

SIPP_PID=$!
echo "SIPp started with PID: $SIPP_PID"

# Run monitor script for 3630 seconds
echo "=== Running Metric Monitor ==="
python3 perf/monitor.py "$SERVER_PID" "$SIPP_PID" 3630

echo "=== Test Completed. Shutting down... ==="
wait "$SIPP_PID" 2>/dev/null || true
mv -f uac_annc_server_bye_*_rtt.csv perf/ 2>/dev/null || true

# Check if NetAnn server is still alive
if kill -0 "$SERVER_PID" 2>/dev/null; then
    echo "Shutting down NetAnn server PID: $SERVER_PID"
    kill "$SERVER_PID" 2>/dev/null || true
    sleep 2
    kill -9 "$SERVER_PID" 2>/dev/null || true
fi

echo "=== Performance Test Finished Successfully ==="
python3 perf/analyze_results.py
