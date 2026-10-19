#!/usr/bin/env bash
export JAVA_HOME="/mnt/c/Users/lenovo/Desktop/VM_Shared_Data/New-Rya/Experiment/Sort+Align_vs_SODA/Clusters_Setup/runtime/wrapper"
export RYA_REAL_JAVA="/usr/lib/jvm/java-17-openjdk-amd64/bin/java"
export RYA_ENCLAVE_LOGDIR="/mnt/c/Users/lenovo/Desktop/VM_Shared_Data/New-Rya/Experiment/Sort+Align_vs_SODA/Clusters_Setup/runtime/logs"
export SPARK_HOME="/opt/spark"
export SPARK_LOCAL_IP=127.0.0.1
export SPARK_LOCAL_DIRS="/home/xiaoqi/spark_clusters_local_1000"
_hard_nofile=$(ulimit -Hn); [ $_hard_nofile = unlimited ] && _hard_nofile=1048576
ulimit -n $_hard_nofile 2>/dev/null || true
