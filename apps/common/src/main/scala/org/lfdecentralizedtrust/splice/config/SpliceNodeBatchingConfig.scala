// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.config

import com.digitalasset.canton.config.*
import com.digitalasset.canton.config.RequireTypes.PositiveNumeric

/** Batching settings of Splice app nodes, which use only the batching settings shared by all nodes.
  * The defaults match Canton's (private) `BatchingConfig` defaults.
  */
final case class SpliceNodeBatchingConfig(
    maxItemsInBatch: PositiveNumeric[Int] = PositiveNumeric.tryCreate(100),
    maxTopologyWriteBatchSize: PositiveNumeric[Int] = PositiveNumeric.tryCreate(1000),
    maxTopologyUpdateBatchSize: PositiveNumeric[Int] = PositiveNumeric.tryCreate(1000),
    parallelism: PositiveNumeric[Int] = PositiveNumeric.tryCreate(8),
    aggregator: BatchAggregatorConfig = BatchAggregatorConfig.Batching(),
    pruningParallelism: PositiveNumeric[Int] = PositiveNumeric.tryCreate(2),
    topologyCacheAggregator: BatchAggregatorConfig = BatchAggregatorConfig.Batching(),
) extends BatchingConfig
