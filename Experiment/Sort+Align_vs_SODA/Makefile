# Makefile for building Gramine SGX Enclave

# Get Java path
JAVA_HOME ?= $(shell dirname $$(dirname $$(readlink -f $$(which java))))

# Default SGX mode enabled
SGX ?= 1

# The jar the enclave runs (a trusted file of the manifest). Default: the Spark harness's jar;
# run_SortAlign_vs_SODA_ComputeOnly.sh passes JAR=<the ComputeOnly jar>.
JAR ?= target/scala-2.12/SortAlignVsSODASpark.jar

# SGX=1, generate not only the manifest but also the signature.
all: java.manifest
ifeq ($(SGX),1)
all: java.manifest.sgx java.sig
endif

# Convert template to manifest
java.manifest: java.manifest.template
	gramine-manifest \
		-Dlog_level=error \
		-Darch_libdir=/lib/x86_64-linux-gnu \
		-Dentry_dir=$(shell pwd) \
		-DJAVA_HOME=$(JAVA_HOME) \
		-Djar=$(JAR) \
		$< > $@

# Generate SGX-specific manifest and signature (ensure SGX signing key is configured)
java.manifest.sgx java.sig: java.manifest $(JAR)
	gramine-sgx-sign \
		--manifest $< \
		--output $@

clean:
	rm -f java.manifest java.manifest.sgx java.sig

.PHONY: all clean
