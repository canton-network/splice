# Copyright © Splice contributors

include cluster/images/splice-base-image-dep.mk

$(dir)/$(docker-build) : $(splice-ui-image)/$(docker-build)
$(dir)/$(docker-push) : $(splice-ui-image)/$(docker-push)
