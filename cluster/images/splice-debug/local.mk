# Copyright © Splice contributors

dir := $(call current_dir)

$(dir)/$(docker-build): $(dir)/target/LICENSE
$(dir)/$(docker-build): build_arg := --build-arg KUBECTL_VERSION=v${KUBECTL_VERSION}
$(dir)/target/LICENSE: ${SPLICE_ROOT}/LICENSE | $(dir)/target
	cp $< $@
