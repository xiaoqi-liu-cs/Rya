# =============================================================================
# Gramine manifest for the NativeSpark DRIVER, which runs on the master.
#
#     make            # sgx   : nativespark-driver.manifest, .manifest.sgx and .sig
#     make SGX=0      # direct: nativespark-driver.manifest only
#     make clean      # needed after changing ENCLAVE_SIZE or MAX_THREADS
#
# Rendered from the same template as the executor enclaves on the workers
# (../Test_Gramine_SparkPi/spark.manifest.template, built there by build.sh), so
# the driver and the executors share one enclave configuration. Only the start
# directory differs: this folder, where the driver writes result_plot/ and
# Reducer_Results/.
#
# NativeSparkJobs.jar is not an input: it is read from /opt/rya/jars, which the template
# lists under allowed_files rather than trusted_files, so rebuilding the JAR does
# not require re-signing.
# =============================================================================

TEMPLATE     := ../Test_Gramine_SparkPi/spark.manifest.template
JAVA_HOME    := $(shell dirname $$(dirname $$(readlink -f $$(which java))))
SPARK_HOME   ?= /opt/spark
RYA_ROOT     ?= /opt/rya
# Same as the master default in build.sh: fits the 96g driver heap (spark.driver.memory).
ENCLAVE_SIZE ?= 128G
MAX_THREADS  ?= 1024
MASTER_IP    := $(shell sed -e 's/\#.*//' -e '/^[[:space:]]*$$/d' ../Clusters_Setup/master.txt | head -1)
LOCAL_IP     := $(shell ip -4 route get $(MASTER_IP) | grep -oP 'src \K\S+' | head -1)

SGX ?= 1
all: nativespark-driver.manifest
ifeq ($(SGX),1)
all: nativespark-driver.manifest.sgx
endif

# $(JAVA_HOME)/bin/java is a prerequisite on purpose. The manifest lists the JVM as a
# TRUSTED file, by hash: an unattended openjdk security upgrade (17.0.20+8 -> 17.0.20.1+1 on
# 2026-09-23) replaces the binary and the signed manifest no longer matches it, so the driver
# dies before Spark starts with
#     [P1:T1:] error: libos_init() failed in init_exec_handle: Operation not permitted (EPERM)
# Without this prerequisite make sees only the template and this Makefile, finds both
# unchanged, and happily reuses the stale signature.
nativespark-driver.manifest: $(TEMPLATE) Makefile $(JAVA_HOME)/bin/java
        gramine-manifest \
                -Dlog_level=error \
                -Djava_home=$(JAVA_HOME) \
                -Dspark_home=$(SPARK_HOME) \
                -Drya_root=$(RYA_ROOT) \
                -Dworker_dir=$(SPARK_HOME)/work \
                -Dscript_dir=$(CURDIR) \
                -Dstart_dir=$(CURDIR) \
                -Dspark_local_ip=$(LOCAL_IP) \
                -Darch_libdir=/lib/x86_64-linux-gnu \
                -Denclave_size=$(ENCLAVE_SIZE) \
                -Dmax_threads=$(MAX_THREADS) \
                $< $@

nativespark-driver.manifest.sgx: nativespark-driver.manifest
        gramine-sgx-sign --manifest $< --output $@

clean:
        rm -f nativespark-driver.manifest nativespark-driver.manifest.sgx nativespark-driver.sig

.PHONY: all clean
