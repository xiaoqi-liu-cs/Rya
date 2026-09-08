#!/usr/bin/env bash
# =============================================================================
# Rya cluster setup 0/2: install everything that has to be downloaded.
#
#     ./00-install-prereqs.sh
#
# Run once on EVERY node. Needs no topology - nothing installed here depends on
# whether the node is the master.
#
# Records what it installed in /opt/rya/prereqs.env, which 01 sources. Install
# locations and version pins therefore live in exactly one file instead of
# being repeated in two that can drift apart.
#
# Idempotent.
# =============================================================================

set -euo pipefail

# --- Pinned versions ---------------------------------------------------------
# Spark 3.2.2 is what the Rya README specifies and what the existing
# single-node results were produced on. Every arm of the comparison (native
# Spark / Weave / Rya) must run this exact build or the differences are not
# attributable to the algorithm. 3.2.x ships as bin-hadoop3.2 (3.3.x is
# bin-hadoop3), so both strings change together if this is ever bumped.
SPARK_VERSION="3.2.2"
SPARK_HADOOP="hadoop3.2"

# sbt is pinned and installed from the official tarball rather than apt.
# sbt normally acts as a launcher that reads the version from the repo's
# project/build.properties, which is why apt's package used to be enough. That
# stopped being true when apt moved to sbt 2.x: the 2.x thin client resolves
# its plugins for sbt 2 / Scala 3 regardless of the pin, so sbt-assembly 2.1.1
# (published only for sbt 1) is reported as not found.
SBT_VERSION="1.12.0"        # must match Rya_Jobs/project/build.properties
SBT_DIR="/opt/sbt"

# JDK 11 for everything Spark touches. Spark 3.2 hits module-access failures on
# 17 that surface as opaque serialization errors rather than clear ones.
# JDK 17 is installed alongside because Client_Data_Process needs it; the two
# coexist, and JAVA_HOME decides which one any given build uses.
JAVA11_HOME="/usr/lib/jvm/java-11-openjdk-amd64"
JAVA17_HOME="/usr/lib/jvm/java-17-openjdk-amd64"

SPARK_DIR="/opt/spark"
RYA_ROOT="/opt/rya"
SPARK_PKG="spark-${SPARK_VERSION}-bin-${SPARK_HADOOP}"
SPARK_URL="https://archive.apache.org/dist/spark/spark-${SPARK_VERSION}/${SPARK_PKG}.tgz"
SBT_URL="https://github.com/sbt/sbt/releases/download/v${SBT_VERSION}/sbt-${SBT_VERSION}.tgz"

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

echo "=== Rya setup 0/2 | $(hostname) | Spark $SPARK_VERSION | sbt $SBT_VERSION ==="

# --- OpenJDK 11 and 17, base packages ----------------------------------------
echo "--- base packages + OpenJDK 11 and 17 ---"
sudo apt-get update -qq
sudo DEBIAN_FRONTEND=noninteractive apt-get install -y -qq \
    openjdk-11-jdk openjdk-17-jdk wget curl git python3 python3-pip \
    apt-transport-https gnupg rsync

# Checked at the explicit path, NOT through `which java`. Installing JDK 17 for
# Client_Data_Process moves the system default, and deriving JAVA_HOME from the
# default would silently hand Spark a JDK it cannot run on.
[[ -x "$JAVA11_HOME/bin/java" ]] || {
    echo "ERROR: JDK 11 not found at $JAVA11_HOME" >&2
    echo "       Installed JDKs:" >&2; ls /usr/lib/jvm/ >&2; exit 1
}
[[ -x "$JAVA17_HOME/bin/java" ]] || {
    echo "ERROR: JDK 17 not found at $JAVA17_HOME" >&2
    echo "       Installed JDKs:" >&2; ls /usr/lib/jvm/ >&2; exit 1
}

# --- sbt ---------------------------------------------------------------------
# Purge, not remove. `apt-get remove` deletes the binaries but leaves the
# package in "rc" state with its config files in place, and /etc/sbt/sbtopts is
# read by ANY sbt launcher, including the one in /opt/sbt. A leftover sbtopts
# can pin -sbt-version or -java-home, which is how a build kept resolving sbt
# 2.0.7 on Java 17 after the 2.x package had supposedly been removed.
# `dpkg -l sbt` also still exits 0 in "rc" state, so the state is checked
# explicitly rather than by the command's exit status.
APT_SBT_STATE="$(dpkg-query -W -f='${db:Status-Abbrev}' sbt 2>/dev/null || true)"
if [[ -n "${APT_SBT_STATE// /}" ]]; then
    echo "--- purging apt sbt (state '${APT_SBT_STATE// /}'; it tracks 2.x and breaks sbt-assembly) ---"
    sudo apt-get purge -y -qq sbt || true
    sudo rm -f /etc/apt/sources.list.d/sbt.list /etc/apt/sources.list.d/sbt_old.list
fi
# Purge should take these with it, but a hand-installed .deb or a manual edit
# leaves them behind, and they override the pinned launcher just the same.
sudo rm -rf /etc/sbt
sudo rm -f /usr/bin/sbt /usr/bin/sbtn /usr/local/bin/sbt /usr/local/bin/sbtn

# The version is read back from the installed tree rather than assumed, so a
# half-extracted or wrong-version /opt/sbt is replaced instead of accepted.
INSTALLED_SBT="$("$SBT_DIR/bin/sbt" --script-version 2>/dev/null || true)"
if [[ "$INSTALLED_SBT" != "$SBT_VERSION" ]]; then
    echo "--- installing sbt $SBT_VERSION from the official tarball ---"
    cd /tmp
    rm -rf /tmp/sbt
    wget -q --show-progress "$SBT_URL"
    tar -xzf "sbt-${SBT_VERSION}.tgz"
    sudo rm -rf "$SBT_DIR"
    sudo mv sbt "$SBT_DIR"
    sudo chown -R "$(id -u):$(id -g)" "$SBT_DIR"
    rm -f "/tmp/sbt-${SBT_VERSION}.tgz"
    cd "$SCRIPT_DIR"
fi

# --- Spark -------------------------------------------------------------------
if [[ ! -x "$SPARK_DIR/bin/spark-submit" ]]; then
    echo "--- downloading Spark $SPARK_VERSION ---"
    cd /tmp
    wget -q --show-progress "$SPARK_URL"
    tar -xzf "${SPARK_PKG}.tgz"
    sudo rm -rf "$SPARK_DIR"
    sudo mv "$SPARK_PKG" "$SPARK_DIR"
    sudo chown -R "$(id -u):$(id -g)" "$SPARK_DIR"
    rm -f "/tmp/${SPARK_PKG}.tgz"
    cd "$SCRIPT_DIR"
fi

# --- Fixed layout for JAR and datasets ---------------------------------------
# Both must exist at the same absolute path on every node: the JAR because
# Gramine fixes sgx.trusted_files at manifest build time and cannot accept a
# runtime-shipped JAR, the dataset because each executor opens file:// paths on
# its own local filesystem.
sudo mkdir -p "${RYA_ROOT}"/{jars,data,manifests,logs}
sudo chown -R "$(id -u):$(id -g)" "$RYA_ROOT"

# Shuffle spill goes to the local NVMe rather than the default /tmp, so shuffle
# I/O is measured against real disk consistently on every node.
mkdir -p /var/tmp/spark-local

# --- Record what was installed -----------------------------------------------
# 01-setup-spark-scala.sh sources this instead of hardcoding the same paths a
# second time. Two copies of a path is how a version bump ends up applied on
# one side only, with the mismatch showing up much later as a build failure.
cat > "$RYA_ROOT/prereqs.env" <<EOF
# Generated by 00-install-prereqs.sh - do not edit by hand.
# Sourced by 01-setup-spark-scala.sh.
SPARK_VERSION=$SPARK_VERSION
SPARK_DIR=$SPARK_DIR
SBT_VERSION=$SBT_VERSION
SBT_DIR=$SBT_DIR
JAVA11_HOME=$JAVA11_HOME
JAVA17_HOME=$JAVA17_HOME
RYA_ROOT=$RYA_ROOT
EOF

# --- Verification ------------------------------------------------------------
# Everything is invoked by absolute path. PATH is 01's concern, not this
# script's, and testing it here would only test this shell's PATH anyway.
echo
JAVA_REPORTED="$("$JAVA11_HOME/bin/java" -version 2>&1 | head -1)"
echo "jdk 11       : $JAVA_REPORTED"
case "$JAVA_REPORTED" in
    *'"11.'*) ;;
    *) echo "  ERROR: $JAVA11_HOME is not JDK 11. Spark 3.2 will fail." >&2; exit 1 ;;
esac

echo "jdk 17       : $("$JAVA17_HOME/bin/java" -version 2>&1 | head -1)"

SBT_REPORTED="$("$SBT_DIR/bin/sbt" --script-version 2>/dev/null || echo unknown)"
echo "sbt          : $SBT_REPORTED  (from $SBT_DIR)"
case "$SBT_REPORTED" in
    1.*) ;;
    *) echo "  ERROR: sbt is not 1.x. sbt-assembly 2.1.1 exists only for sbt 1," >&2
       echo "         and an sbt 2 launcher ignores project/build.properties." >&2; exit 1 ;;
esac

# Anything that can override the pinned launcher. Besides the project's
# build.properties, sbt reads /etc/sbt/sbtopts, ~/.sbtopts and $SBT_OPTS, and an
# -sbt-version or -java-home in any of them wins silently - the build then runs
# a different sbt on a different JDK than everything reported above.
for f in /etc/sbt/sbtopts "$HOME/.sbtopts"; do
    [[ -e "$f" ]] && {
        echo "  ERROR: $f exists and overrides the pinned sbt/JDK:" >&2
        grep -vE '^[[:space:]]*(#|$)' "$f" >&2 || true
        echo "         Remove it and re-run." >&2; exit 1
    }
done
STRAY="$(ls /usr/bin/sbt /usr/bin/sbtn /usr/local/bin/sbt /usr/local/bin/sbtn \
             /snap/bin/sbt "$HOME/.local/bin/sbt" 2>/dev/null || true)"
[[ -z "$STRAY" ]] || {
    echo "  ERROR: another sbt is installed and can shadow $SBT_DIR:" >&2
    echo "$STRAY" >&2; exit 1
}
[[ -z "${SBT_OPTS:-}" ]] \
    || echo "  WARNING: SBT_OPTS is set ('$SBT_OPTS') and overrides launcher defaults."
echo "sbt overrides: none"

# A pinned launcher is not a pinned build. The sbt on PATH is only a shell
# script; the version that actually runs comes from the project's
# project/build.properties, and the launcher will happily download and run an
# sbt 2.x named there - which then resolves plugins as sbt2_3 and fails on
# sbt-assembly 2.1.1, and picks its own JDK 17 through coursier, ignoring
# JAVA_HOME. Reporting the launcher version alone hides all of that, so every
# build.properties under $HOME is checked against the pin.
# A warning, not an error: these files belong to the repositories, not to this
# script, and correcting one is the repository owner's call.
SBT_PIN_MISMATCH=0
while IFS= read -r bp; do
    want="$(grep -oP '^[[:space:]]*sbt\.version[[:space:]]*=[[:space:]]*\K\S+' "$bp" 2>/dev/null || true)"
    [[ -z "$want" || "$want" == "$SBT_VERSION" ]] && continue
    echo "  WARNING: $bp pins sbt.version=$want, not $SBT_VERSION;" >&2
    echo "           that build will run sbt $want regardless of $SBT_DIR." >&2
    SBT_PIN_MISMATCH=1
done < <(find "$HOME" -maxdepth 5 -type f -name build.properties -path '*/project/*' 2>/dev/null)
[[ $SBT_PIN_MISMATCH -eq 0 ]] && echo "build pins   : all agree with sbt $SBT_VERSION"

echo -n "spark-submit : "; "$SPARK_DIR/bin/spark-submit" --version 2>&1 | grep -m1 version || true
echo "recorded     : $RYA_ROOT/prereqs.env"
echo "=== 0/2 done. Next: ./01-setup-spark-scala.sh ==="
