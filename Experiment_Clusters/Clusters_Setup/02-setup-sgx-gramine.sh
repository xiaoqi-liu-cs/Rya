#!/usr/bin/env bash
# =============================================================================
# Rya cluster setup 2/2: Intel SGX runtime and Gramine LibOS.
#
#     ./02-setup-sgx-gramine.sh
#
# Run on EVERY node, after 01-setup-spark-scala.sh. No arguments.
# EPC reporting lives in 00-check-hardware.sh, not here.
#
# Idempotent. An existing enclave signing key is never regenerated.
# =============================================================================

set -euo pipefail

RYA_ROOT="/opt/rya"
CODENAME="$(lsb_release -sc)"
KEY_PATH="$HOME/.config/gramine/enclave-key.pem"

echo "=== Rya setup 2/2 | $(hostname) | ubuntu $CODENAME | kernel $(uname -r) ==="

# --- Pre-flight --------------------------------------------------------------
# Fail here rather than half way through an install. SGX on the Xeon Scalable
# line starts with the 3rd generation (Ice Lake-SP); if the flag is absent it is
# disabled in BIOS and a Chameleon ticket is required first.
grep -qw sgx /proc/cpuinfo \
    || { echo "ERROR: no sgx CPU flag - SGX is disabled in BIOS. Run 00-check-hardware.sh." >&2; exit 1; }
[[ -e /dev/sgx_enclave ]] \
    || echo "WARNING: /dev/sgx_enclave missing; gramine-sgx will not work (gramine-direct still will)."

# The cc user needs to open /dev/sgx_enclave without root.
if getent group sgx >/dev/null 2>&1 && ! id -nG "$USER" | grep -qw sgx; then
    echo "--- adding $USER to the sgx group ---"
    sudo usermod -aG sgx "$USER"
    NEED_RELOGIN=1
fi

# --- Gramine -----------------------------------------------------------------
if ! command -v gramine-sgx >/dev/null 2>&1; then
    echo "--- Gramine ---"
    sudo curl -fsSLo /usr/share/keyrings/gramine-keyring.gpg \
        https://packages.gramineproject.io/gramine-keyring.gpg
    echo "deb [arch=amd64 signed-by=/usr/share/keyrings/gramine-keyring.gpg] https://packages.gramineproject.io/ ${CODENAME} main" \
        | sudo tee /etc/apt/sources.list.d/gramine.list >/dev/null
    sudo apt-get update -qq
    sudo DEBIAN_FRONTEND=noninteractive apt-get install -y -qq gramine
fi

# --- Intel SGX AESM ----------------------------------------------------------
# Rya's manifests set remote_attestation = "none", but the launch plugin is
# still needed for enclaves to start at all.
if ! dpkg -l 2>/dev/null | grep -q sgx-aesm-service; then
    echo "--- Intel SGX AESM ---"
    curl -fsSLo /tmp/sgx.key https://download.01.org/intel-sgx/sgx_repo/ubuntu/intel-sgx-deb.key
    sudo install -m 644 /tmp/sgx.key /usr/share/keyrings/intel-sgx-deb.asc
    echo "deb [arch=amd64 signed-by=/usr/share/keyrings/intel-sgx-deb.asc] https://download.01.org/intel-sgx/sgx_repo/ubuntu ${CODENAME} main" \
        | sudo tee /etc/apt/sources.list.d/intel-sgx.list >/dev/null
    sudo apt-get update -qq
    sudo DEBIAN_FRONTEND=noninteractive apt-get install -y -qq \
        sgx-aesm-service libsgx-aesm-launch-plugin libsgx-aesm-ecdsa-plugin
    rm -f /tmp/sgx.key
fi
sudo systemctl enable --now aesmd

# --- Enclave signing key -----------------------------------------------------
# Per node, never shared and never regenerated: regenerating silently changes
# every enclave measurement on this node. A differing MRSIGNER across nodes is
# harmless here because the enclaves do not mutually attest.
if [[ ! -f "$KEY_PATH" ]]; then
    echo "--- generating enclave signing key ---"
    gramine-sgx-gen-private-key
fi

# --- Python tooling ----------------------------------------------------------
# Used by the Rya build and the data-generation scripts.
echo "--- python deps ---"
sudo DEBIAN_FRONTEND=noninteractive apt-get install -y -qq python3-pip
sudo pip3 install --quiet numpy scipy
if ! command -v poetry >/dev/null 2>&1 && [[ ! -x "$HOME/.local/bin/poetry" ]]; then
    curl -sSL https://install.python-poetry.org | python3 -
fi
grep -qF '.local/bin' ~/.bashrc || echo 'export PATH="$HOME/.local/bin:$PATH"' >> ~/.bashrc
export PATH="$HOME/.local/bin:$PATH"

# --- Verification ------------------------------------------------------------
echo
echo -n "gramine-direct : "; gramine-direct --help >/dev/null 2>&1 && echo OK || echo FAILED
echo -n "gramine-sgx    : "; command -v gramine-sgx >/dev/null 2>&1 && echo OK || echo FAILED
echo -n "aesmd          : "; systemctl is-active aesmd || true
echo -n "sgx device     : "; [[ -e /dev/sgx_enclave ]] && echo present || echo MISSING
echo -n "signing key    : "; [[ -f "$KEY_PATH" ]] && echo present || echo MISSING
echo "SUMMARY: $(hostname) | gramine $(gramine-sgx --version 2>/dev/null | head -1 || echo '?') | aesmd $(systemctl is-active aesmd 2>/dev/null) | sgx-dev $([[ -e /dev/sgx_enclave ]] && echo yes || echo no)"
[[ -n "${NEED_RELOGIN:-}" ]] && echo "NOTE: log out and back in for the sgx group to take effect."
echo "=== 2/2 done ==="
