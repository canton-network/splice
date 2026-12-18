# Copyright © Splice contributors

dir := $(call current_dir)

rpc-script := $(dir)/target/gha-runner-rpc.py
rpc-source := ${SPLICE_ROOT}/.github/runners/runner-container-hooks/packages/k8s-workflow/gha-runner-rpc.py

$(dir)/$(docker-build): $(dir)/target/LICENSE $(rpc-script)

$(dir)/target/LICENSE: ${SPLICE_ROOT}/LICENSE | $(dir)/target
	cp $< $@

$(rpc-script): $(rpc-source) | $(dir)/target
	cp $< $@
