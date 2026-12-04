..
   Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
..
   SPDX-License-Identifier: Apache-2.0



.. _package-featured-app-proxies:

splice-util-featured-app-proxies docs
=====================================

.. warning::

   This package is deprecated. Use :ref:`splice-util-token-standard-wallet <package-splice-util-token-standard-wallet>`
   for batch operations instead.

   The choices of the ``DelegateProxy`` and the ``WalletUserProxy`` fetch the featured app right of the provider, so they only work while the provider
   is an observer of that right. They fail if the featured app right is not visible to the provider,
   i.e., if its ``providerIsObserver`` field is set to ``Some False``.

Optional package simplifying the integration of featured apps with the token standard.
Not uploaded by default to a validator node.

.. toctree::
   :maxdepth: 3
   :titlesonly:

{{{body}}}
