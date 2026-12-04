..
   Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
..
   SPDX-License-Identifier: Apache-2.0

.. _package-batched-markers:

splice-util-batched-markers docs
================================

.. warning::

   This package is deprecated. Use :ref:`splice-util-token-standard-wallet <package-splice-util-token-standard-wallet>`
   for batch operations instead.

   The choices of the ``BatchedMarkersProxy`` fetch the featured app right of the provider, so they only work while the provider
   is an observer of that right. They fail if the featured app right is not visible to the provider,
   i.e., if its ``providerIsObserver`` field is set to ``Some False``.

This package provides the ``BatchedMarkersProxy`` contract which can
be used to create a batch of ``FeaturedAppActivityMarkers`` in a
transaction with a single view which is more efficient to process. To
use it first create one long-lived ``BatchedMarkersProxy`` contract
and then use ``BatchedMarkersProxy_CreateMarkers`` to create the
actual markers. Note that for this to work all beneficiaries and the
provider must have vetted the DAR.

.. toctree::
   :maxdepth: 3
   :titlesonly:

{{{body}}}
