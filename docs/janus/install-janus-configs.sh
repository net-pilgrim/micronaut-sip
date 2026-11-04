#!/bin/bash
# Script to install Janus configurations

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
CONFIG_DIR="${SCRIPT_DIR}/janus-configs"

echo "Copying Janus configuration files from ${CONFIG_DIR}..."

# Backup existing configs
sudo cp /opt/janus/etc/janus/janus.jcfg /opt/janus/etc/janus/janus.jcfg.backup 2>/dev/null || true
sudo cp /opt/janus/etc/janus/janus.plugin.sip.jcfg /opt/janus/etc/janus/janus.plugin.sip.jcfg.backup 2>/dev/null || true
sudo cp /opt/janus/etc/janus/janus.transport.websockets.jcfg /opt/janus/etc/janus/janus.transport.websockets.jcfg.backup 2>/dev/null || true

# Copy new configs
sudo cp "${CONFIG_DIR}/janus.jcfg" /opt/janus/etc/janus/janus.jcfg
sudo cp "${CONFIG_DIR}/janus.plugin.sip.jcfg" /opt/janus/etc/janus/janus.plugin.sip.jcfg
sudo cp "${CONFIG_DIR}/janus.transport.websockets.jcfg" /opt/janus/etc/janus/janus.transport.websockets.jcfg

echo "Configuration files installed successfully"
echo "You can now start Janus with: /opt/janus/bin/janus"
