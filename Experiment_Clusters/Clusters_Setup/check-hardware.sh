#!/usr/bin/env bash
# =============================================================================
# Rya cluster: report whether a node is usable, and whether it is comparable
# with the other nodes.
#
#     ./00-check-hardware.sh
#
# Run BEFORE 01/02. If SGX is disabled in BIOS, nothing else works on that node
# and a Chameleon ticket is needed first.
#
# The last line is a single greppable SUMMARY, so the whole cluster can be
# compared at a glance. Every node must report the same EPC size; a node with a
# different EPC is not comparable with the others.
# =============================================================================

set -uo pipefail   # deliberately no -e: this reports, it must not abort

# --- SGX capability ----------------------------------------------------------
# sgx    = supported by the CPU and enabled in BIOS
# sgx_lc = flexible launch control, required by the in-kernel driver
SGX_FLAGS=$(grep -m1 '^flags' /proc/cpuinfo | tr ' ' '\n' | grep -E '^sgx' | tr '\n' ' ')
if [[ -n "$SGX_FLAGS" && -e /dev/sgx_enclave ]]; then
    SGX="YES"
else
    SGX="NO"
fi

# --- EPC size ----------------------------------------------------------------
# The kernel driver logs one line per EPC section at boot, one section per
# socket on Ice Lake-SP. Summing the ranges is the most reliable measurement
# available on this kernel.
EPC_LINES=$(sudo dmesg 2>/dev/null | grep -i "sgx: EPC section")
EPC_GIB=$(echo "$EPC_LINES" | grep -oP 'EPC section 0x\K[0-9a-f]+-0x[0-9a-f]+' \
    | awk -F'-0x' '{ t += strtonum("0x"$2) - strtonum("0x"$1) }
                   END { if (t > 0) printf "%.1f", t/1024/1024/1024; else print "0" }')

# --- Memory ------------------------------------------------------------------
# EPC is carved out of DRAM as Processor Reserved Memory and is NOT visible to
# the OS, so installed-minus-visible is an independent check on the EPC number.
VISIBLE=$(free -g | awk '/^Mem:/ {print $2}')
INSTALLED=$(sudo dmidecode -t memory 2>/dev/null \
    | awk '/^\tSize: [0-9]+ (MB|GB)/ {if ($3=="GB") s+=$2; else s+=$2/1024} END {print s}')

echo "=============================================================="
echo " $(hostname)   $(date -u '+%F %T UTC')"
echo "=============================================================="
echo "CPU        : $(lscpu | awk -F: '/Model name/{gsub(/^ +/,"",$2); print $2}') / $(nproc) threads"
echo "Kernel     : $(uname -r)"
echo "Memory     : ${VISIBLE} GiB visible of ${INSTALLED:-?} GiB installed"
echo "SGX flags  : ${SGX_FLAGS:-NONE}"
echo "SGX device : $([[ -e /dev/sgx_enclave ]] && echo present || echo MISSING)"
echo "EPC        : ${EPC_GIB} GiB"
[[ -n "$EPC_LINES" ]] && echo "$EPC_LINES" | sed 's/^/             /'
echo "Disk free  : $(df -h /var/tmp | awk 'NR==2 {print $4}') on /var/tmp"
echo
if [[ "$SGX" == "YES" ]]; then
    echo "VERDICT: usable. Check the EPC matches the other nodes."
else
    echo "VERDICT: NOT usable - SGX is disabled in BIOS. File a Chameleon ticket."
fi
echo "SUMMARY: $(hostname) | kernel $(uname -r) | RAM ${VISIBLE}/${INSTALLED:-?} GiB | SGX ${SGX} | EPC ${EPC_GIB} GiB"
