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

nativespark-driver.manifest: $(TEMPLATE) Makefile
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
