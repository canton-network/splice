# Copyright © Splice contributors

dir := $(call current_dir)

$(dir)/$(docker-build): build_arg := --build-arg canton_version=${CANTON_VERSION} --build-arg image_sha256=${CANTON_BASE_IMAGE_SHA256}
