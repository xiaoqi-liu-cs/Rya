# Get Java path
JAVA_HOME ?= $(shell dirname $$(dirname $$(readlink -f $$(which java))))

# Default SGX mode enabled
SGX ?= 1

# Generate targets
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
		$< > $@

# Generate SGX-specific manifest and signature
java.manifest.sgx java.sig: java.manifest target/scala-2.12/Rya_Benchmark_EnigMap_Assembly.jar
	gramine-sgx-sign \
		--manifest $< \
		--output $@

clean:
	rm -f java.manifest java.manifest.sgx java.sig

.PHONY: all clean

