// Copyright © Splice contributors

package org.lfdecentralizedtrust.splice.console

import org.lfdecentralizedtrust.splice.admin.api.client.commands.HttpCommand
import com.digitalasset.canton.console.ConsoleCommandResult

trait HttpCommandRunner {

  /** Run an HTTP command and return its result.
    * HTTP variant of Canton’s AdminCommandRunner.
    */
  protected[console] def httpCommand[Res, Result, Client](
      httpCommand: HttpCommand[Res, Result, Client],
      basePath: Option[String] = None,
  ): ConsoleCommandResult[Result]
}
