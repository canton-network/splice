// Copyright © Splice contributors

package org.lfdecentralizedtrust.splice.environment

import org.lfdecentralizedtrust.splice.config.SharedSpliceAppParameters
import org.lfdecentralizedtrust.splice.splitwell.{SplitwellApp, SplitwellAppBootstrap}
import org.lfdecentralizedtrust.splice.splitwell.config.SplitwellAppBackendConfig
import com.digitalasset.canton.concurrent.ExecutionContextIdlenessExecutorService
import com.digitalasset.canton.config.ProcessingTimeout
import com.digitalasset.canton.environment.ManagedNodes
import com.digitalasset.canton.logging.NamedLoggerFactory

/** Splitwell app instances. */
class SplitwellApps(
    create: (String, SplitwellAppBackendConfig) => SplitwellAppBootstrap,
    _timeouts: ProcessingTimeout,
    configs: Map[String, SplitwellAppBackendConfig],
    parametersFor: String => SharedSpliceAppParameters,
    _loggerFactory: NamedLoggerFactory,
)(implicit
    protected val executionContext: ExecutionContextIdlenessExecutorService
) extends ManagedNodes[
      SplitwellApp,
      SplitwellAppBackendConfig,
      SharedSpliceAppParameters,
      SplitwellAppBootstrap,
    ](
      create,
      _timeouts,
      configs,
      parametersFor,
      startUpGroup = 0,
      _loggerFactory,
    ) {}
