// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

import sbt._
import sbt.io.Hash

object PortableFileFunction {

  /** Replacement for `sbt.util.FileFunction.cached(..., FileInfo.hash)`.
    *
    * `FileFunction.cached` cannot be used across different workspace paths
    * because sbt's `FileInfo.hash` and `FileInfo.exists` JSON formats hardcode
    * `CacheImplicits.fileStringIso`, which serializes every input and output
    * `File` as an absolute `file://` URI and provides no hook to relativize
    * paths. Restoring the cache under a different root therefore causes every
    * input to mismatch and every cached output path to point to the old
    * workspace.
    */
  def cached(cacheDirectory: File, root: File)(
      action: Set[File] => Set[File]
  ): Set[File] => Set[File] = { inputs =>
    val stateFile = cacheDirectory / "portable-cache"
    val inputState = inputs.toSeq.map(describeInput(root, _)).distinct.sorted
    val cachedOutputs = readState(stateFile).collect {
      case State(previousInputs, outputs) if previousInputs == inputState =>
        outputs.map(resolve(root, _))
    }
    cachedOutputs.filter(_.forall(_.exists)) match {
      case Some(outputs) => outputs.toSet
      case None =>
        val outputs = action(inputs)
        writeState(
          stateFile,
          State(inputState, outputs.toSeq.map(relativePath(root, _)).distinct.sorted),
        )
        outputs
    }
  }

  private case class State(inputs: Seq[String], outputs: Seq[String])

  private val inputPrefix = "in\t"
  private val outputPrefix = "out\t"

  private def describeInput(root: File, file: File): String = {
    val content =
      if (file.isFile) Hash.toHex(Hash(file))
      else if (file.isDirectory) "directory"
      else "missing"
    s"${relativePath(root, file)}\t$content"
  }

  private def relativePath(root: File, file: File): String =
    IO.relativize(root, file).getOrElse(file.getAbsolutePath)

  private def resolve(root: File, path: String): File = {
    val file = new File(path)
    if (file.isAbsolute) file else root / path
  }

  private def readState(stateFile: File): Option[State] =
    if (stateFile.isFile) {
      val lines = IO.readLines(stateFile)
      Some(
        State(
          lines.filter(_.startsWith(inputPrefix)).map(_.stripPrefix(inputPrefix)),
          lines.filter(_.startsWith(outputPrefix)).map(_.stripPrefix(outputPrefix)),
        )
      )
    } else None

  private def writeState(stateFile: File, state: State): Unit =
    IO.writeLines(
      stateFile,
      state.inputs.map(inputPrefix + _) ++ state.outputs.map(outputPrefix + _),
    )
}
