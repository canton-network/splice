# Copyright © Splice contributors

dir := $(call current_dir)

target-load-tester := $(dir)/target/test
load-tester := ${SPLICE_ROOT}/load-tester/dist

$(dir)/$(docker-build): $(target-load-tester)  $(dir)/target/LICENSE

$(target-load-tester): $(load-tester) | $(dir)/target
	cp -r $< $@

$(dir)/target/LICENSE: ${SPLICE_ROOT}/LICENSE | $(dir)/target
	cp $< $@
