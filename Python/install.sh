#!/usr/bin/env bash
# ─────────────────────────────────────────────────────────────────────────────
# mole — installer
# Installs the mole server as a systemd service that starts on boot.
#
# Usage:
#   sudo bash install.sh [OPTIONS]
#
# Options:
#   --broker      MQTT broker address        (default: localhost)
#   --port        MQTT broker port           (default: 1883)
#   --device-id   Device identifier          (default: hostname)
#   --username    MQTT username              (optional)
#   --password    MQTT password              (optional)
#   --shell       Shell to expose            (default: /bin/bash)
#   --tls         Enable TLS
#   --tls-port    Port used with --tls when --port is 1883 (default: 8883;
#                 use 1883 for brokers with TLS on 1883)
#   --user        System user to run as      (default: current user)
#   --install-dir Installation directory     (default: /opt/mole)
#   --uninstall   Remove mole service
# ─────────────────────────────────────────────────────────────────────────────

set -euo pipefail

# ── colours ──────────────────────────────────────────────────────────────────
RED='\033[0;31m'; GREEN='\033[0;32m'; YELLOW='\033[1;33m'
CYAN='\033[0;36m'; BOLD='\033[1m'; RESET='\033[0m'

info()    { echo -e "${CYAN}[mole]${RESET} $*"; }
success() { echo -e "${GREEN}[mole]${RESET} $*"; }
warn()    { echo -e "${YELLOW}[mole]${RESET} $*"; }
error()   { echo -e "${RED}[mole] ERROR:${RESET} $*" >&2; exit 1; }

# ── defaults ─────────────────────────────────────────────────────────────────
BROKER="localhost"
PORT="1883"
DEVICE_ID="$(hostname -s)"
USERNAME=""
PASSWORD=""
SHELL_BIN="/bin/bash"
TLS=""
TLS_PORT="8883"
RUN_AS="${SUDO_USER:-$USER}"
INSTALL_DIR="/opt/mole"
UNINSTALL=0
SERVICE_NAME="mole"

# ── parse arguments ───────────────────────────────────────────────────────────
while [[ $# -gt 0 ]]; do
    case "$1" in
        --broker)      BROKER="$2";     shift 2 ;;
        --port)        PORT="$2";       shift 2 ;;
        --device-id)   DEVICE_ID="$2";  shift 2 ;;
        --username)    USERNAME="$2";   shift 2 ;;
        --password)    PASSWORD="$2";   shift 2 ;;
        # strip surrounding quotes if passed with quotes
        --shell)       SHELL_BIN="$2";  shift 2 ;;
        --tls)         TLS="--tls";     shift   ;;
        --tls-port)    TLS_PORT="$2";   shift 2 ;;
        --user)        RUN_AS="$2";     shift 2 ;;
        --install-dir) INSTALL_DIR="$2";shift 2 ;;
        --uninstall)   UNINSTALL=1;     shift   ;;
        *) error "Unknown option: $1" ;;
    esac
done

# ── check root ────────────────────────────────────────────────────────────────
if [[ $EUID -ne 0 ]]; then
    error "Please run with sudo: sudo bash install.sh"
fi

# ── uninstall ─────────────────────────────────────────────────────────────────
if [[ $UNINSTALL -eq 1 ]]; then
    info "Removing mole service..."
    systemctl stop  "$SERVICE_NAME" 2>/dev/null || true
    systemctl disable "$SERVICE_NAME" 2>/dev/null || true
    rm -f "/etc/systemd/system/${SERVICE_NAME}.service"
    systemctl daemon-reload
    success "Service removed. Files in ${INSTALL_DIR} were kept."
    exit 0
fi

# ── checks ────────────────────────────────────────────────────────────────────
command -v python3 >/dev/null || error "python3 not found"
id "$RUN_AS" >/dev/null 2>&1 || error "User '$RUN_AS' not found"

PYTHON="$(command -v python3)"
info "Using Python: $PYTHON"
info "Running as user: $RUN_AS"

# ── install directory ─────────────────────────────────────────────────────────
info "Installing to ${INSTALL_DIR} ..."
mkdir -p "$INSTALL_DIR"

# copy server script
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cp "${SCRIPT_DIR}/server.py" "${INSTALL_DIR}/server.py"
chown -R "$RUN_AS:$RUN_AS" "$INSTALL_DIR"
success "Copied server.py to ${INSTALL_DIR}"

# ── virtual environment ───────────────────────────────────────────────────────
VENV_DIR="${INSTALL_DIR}/.venv"
if [[ ! -d "$VENV_DIR" ]]; then
    info "Creating virtual environment..."
    # try with pip, fall back to --without-pip if ensurepip is unavailable
    python3 -m venv "$VENV_DIR" 2>/dev/null ||         python3 -m venv --without-pip "$VENV_DIR"
    chown -R "$RUN_AS:$RUN_AS" "$VENV_DIR"
fi

VENV_PYTHON="${VENV_DIR}/bin/python3"

# ensure pip is available inside the venv
if ! "$VENV_PYTHON" -m pip --version &>/dev/null; then
    info "pip not found in venv — bootstrapping with get-pip.py ..."
    TMP_PIP="$(mktemp /tmp/get-pip.XXXXXX.py)"
    PY_VER="$("$VENV_PYTHON" -c 'import sys; print(f"{sys.version_info.major}.{sys.version_info.minor}")')"
    PIP_URL="https://bootstrap.pypa.io/get-pip.py"
    if [[ "$PY_VER" == "3.8" ]]; then
        PIP_URL="https://bootstrap.pypa.io/pip/3.8/get-pip.py"
    elif [[ "$PY_VER" == "3.9" ]]; then
        PIP_URL="https://bootstrap.pypa.io/pip/3.9/get-pip.py"
    fi
    if command -v curl &>/dev/null; then
        curl -fsSL "$PIP_URL" -o "$TMP_PIP"
    elif command -v wget &>/dev/null; then
        wget -qO "$TMP_PIP" "$PIP_URL"
    else
        error "Neither curl nor wget found — cannot bootstrap pip"
    fi
    "$VENV_PYTHON" "$TMP_PIP" --quiet
    rm -f "$TMP_PIP"
    chown -R "$RUN_AS:$RUN_AS" "$VENV_DIR"
fi

info "Installing paho-mqtt..."
"$VENV_PYTHON" -m pip install --quiet --upgrade paho-mqtt
chown -R "$RUN_AS:$RUN_AS" "$VENV_DIR"
success "paho-mqtt installed"

# ── write environment file (handles special chars in password) ────────────────
ENV_FILE="${INSTALL_DIR}/mole.env"
cat > "$ENV_FILE" << ENVEOF
MOLE_BROKER=${BROKER}
MOLE_PORT=${PORT}
MOLE_DEVICE_ID=${DEVICE_ID}
MOLE_USERNAME=${USERNAME}
MOLE_PASSWORD=${PASSWORD}
MOLE_SHELL=${SHELL_BIN}
MOLE_TLS=${TLS}
MOLE_TLS_PORT=${TLS_PORT}
ENVEOF
chmod 600 "$ENV_FILE"
chown "$RUN_AS:$RUN_AS" "$ENV_FILE"
success "Environment file written to ${ENV_FILE}"

# ── build ExecStart ───────────────────────────────────────────────────────────
# systemd expands ${VAR} from EnvironmentFile before launching the process.
# Credentials are NOT passed as arguments (they would show up in `ps`):
# server.py reads MOLE_USERNAME / MOLE_PASSWORD straight from the environment.
TLS_ARG=""
[[ -n "$TLS" ]] && TLS_ARG="--tls"
EXEC_CMD="${VENV_PYTHON} ${INSTALL_DIR}/server.py"
EXEC_CMD+=" --broker \${MOLE_BROKER}"
EXEC_CMD+=" --port \${MOLE_PORT}"
EXEC_CMD+=" --device-id \${MOLE_DEVICE_ID}"
EXEC_CMD+=" --shell \${MOLE_SHELL}"
[[ -n "$TLS" ]] && EXEC_CMD+=" --tls"

# ── write config file ─────────────────────────────────────────────────────────
CONFIG_FILE="${INSTALL_DIR}/mole.conf"
cat > "$CONFIG_FILE" << EOF
# mole configuration (for reference — the service reads mole.env;
# credentials are kept only there)
BROKER=${BROKER}
PORT=${PORT}
DEVICE_ID=${DEVICE_ID}
USERNAME=${USERNAME}
SHELL=${SHELL_BIN}
TLS=${TLS}
TLS_PORT=${TLS_PORT}
EOF
chown "$RUN_AS:$RUN_AS" "$CONFIG_FILE"
chmod 600 "$CONFIG_FILE"
success "Config saved to ${CONFIG_FILE}"

# ── write systemd unit ────────────────────────────────────────────────────────
UNIT_FILE="/etc/systemd/system/${SERVICE_NAME}.service"
cat > "$UNIT_FILE" << EOF
[Unit]
Description=mole — remote bash shell over MQTT
Documentation=https://github.com/yourusername/mole
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
User=${RUN_AS}
WorkingDirectory=${INSTALL_DIR}
EnvironmentFile=${INSTALL_DIR}/mole.env
ExecStart=${EXEC_CMD}
Restart=always
RestartSec=10
StandardOutput=journal
StandardError=journal
SyslogIdentifier=mole

# Restart on failure but not on clean exit
SuccessExitStatus=0
RestartPreventExitStatus=0

[Install]
WantedBy=multi-user.target
EOF

success "Systemd unit written to ${UNIT_FILE}"

# ── enable and start ──────────────────────────────────────────────────────────
systemctl daemon-reload
systemctl enable "$SERVICE_NAME"
systemctl restart "$SERVICE_NAME"

sleep 2
STATUS="$(systemctl is-active "$SERVICE_NAME" 2>/dev/null || true)"

echo ""
echo -e "${BOLD}─────────────────────────────────────────────${RESET}"
if [[ "$STATUS" == "active" ]]; then
    success "mole is running! (${STATUS})"
else
    warn "Service status: ${STATUS}"
    warn "Check logs with: journalctl -u mole -f"
fi
echo ""
echo -e "  ${CYAN}Device ID:${RESET}  ${DEVICE_ID}"
echo -e "  ${CYAN}Broker:${RESET}     ${BROKER}:${PORT}"
echo -e "  ${CYAN}Shell:${RESET}      ${SHELL_BIN}"
echo -e "  ${CYAN}Install dir:${RESET} ${INSTALL_DIR}"
echo ""
echo -e "  ${BOLD}Useful commands:${RESET}"
echo -e "    systemctl status mole"
echo -e "    journalctl -u mole -f"
echo -e "    systemctl restart mole"
echo -e "    sudo bash install.sh --uninstall"
echo -e "${BOLD}─────────────────────────────────────────────${RESET}"
echo ""
