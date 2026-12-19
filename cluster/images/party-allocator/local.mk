# Copyright © Splice contributors

dir := $(call current_dir)

target-party-allocator := $(dir)/target/bundle.js
party-allocator := ${SPLICE_ROOT}/party-allocator/build/bundle.js

$(dir)/$(docker-build): $(target-party-allocator)  $(dir)/target/LICENSE  $(dir)/entrypoint.sh

$(target-party-allocator): $(party-allocator) | $(dir)/target
	cp -r $< $@

$(dir)/target/LICENSE: ${SPLICE_ROOT}/LICENSE | $(dir)/target
	cp $< $@
