// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

import de.heikoseeberger.sbtheader.FileType.firstLinePattern
import sbt.Keys.*
import sbt.*
import de.heikoseeberger.sbtheader.HeaderPlugin.autoImport.{
  HeaderLicense,
  HeaderPattern,
  headerEmptyLine,
  headerLicense,
  headerMappings,
}
import de.heikoseeberger.sbtheader.HeaderPlugin.autoImport.HeaderPattern.commentStartingWith
import de.heikoseeberger.sbtheader.{
  CommentCreator,
  CommentStyle => HeaderCommentStyle,
  FileType => HeaderFileType,
}
import de.heikoseeberger.sbtheader.HeaderPlugin.autoImport.{headerResources, headerSources}

object Headers {

  lazy val NoHeaderSettings = Seq(
    headerLicense := Some(HeaderLicense.Custom("")),
    headerSources / excludeFilter := "*",
    headerResources / excludeFilter := "*",
  )

  val ApacheDAHeaderLicense = Some(
    HeaderLicense
      .Custom(
        """|Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
         |SPDX-License-Identifier: Apache-2.0
         |""".stripMargin
      )
  )

  // ---------------------------------------------------------------------------
  // File collection
  //
  // Files are listed with `git ls-files` instead of sbt's `base ** "*.ext"` walks. The walks
  // descend into node_modules, target and canton/ (and every exclusion needs another full walk),
  // which dominated the runtime of headerCheck/headerCreate. Git only lists tracked files plus
  // untracked files that are not ignored, which is exactly the set that needs a header.
  //
  // Paths handed to the predicates are relative to the project's base directory and use '/'.
  // ---------------------------------------------------------------------------

  // Environment variable naming the commit that `.daml` files are compared against, see
  // `changedDamlFiles`. Needed on shallow clones (CI) where `origin/main` is not available.
  val HeaderBaseRefEnv = "HEADER_BASE_REF"

  private def git(dir: File, args: String*): Option[String] =
    scala.util
      .Try(
        scala.sys.process
          .Process(Seq("git", "-C", dir.getAbsolutePath) ++ args)
          .!!(scala.sys.process.ProcessLogger(_ => ()))
      )
      .toOption

  // NUL-separated output of `git ... -z`
  private def paths(output: String): Seq[String] =
    output.split('\u0000').toSeq.filter(_.nonEmpty)

  private def fileName(path: String): String = path.substring(path.lastIndexOf('/') + 1)

  // Is `path` below a directory called `dirName` (at any depth)?
  private def inDir(path: String, dirName: String): Boolean =
    path.split('/').dropRight(1).contains(dirName)

  // Tracked and untracked-but-not-ignored files below `base`, matching one of `pathspecs` (git
  // globs; `*` also matches `/`) and the `keep` predicate.
  private def gitFiles(base: File, pathspecs: String*)(keep: String => Boolean): Seq[File] =
    if (!base.isDirectory) Seq.empty
    else {
      val listed = git(
        base,
        Seq("ls-files", "-z", "--cached", "--others", "--exclude-standard", "--") ++ pathspecs: _*
      ).getOrElse(sys.error(s"`git ls-files` failed in $base; are the sources inside a git checkout?"))
      paths(listed).distinct.filter(keep).map(base / _).filter(_.isFile)
    }

  // Policy for `.daml` files: their header is only updated when the file is modified anyway,
  // because rewriting the header of an otherwise unchanged file changes its dar (and hence needs a
  // new package version, see `dars.lock`). So we only include `.daml` files that are new or modified
  // compared to the merge base with `origin/main` (or `$HEADER_BASE_REF`, if set), including
  // uncommitted changes. Untouched files keep whatever header they have, and are neither
  // checked nor rewritten.
  private def changedDamlFiles(base: File, log: Logger): Seq[File] =
    if (!base.isDirectory) Seq.empty
    else {
      val explicitRef = sys.env.get(HeaderBaseRefEnv).map(_.trim).filter(_.nonEmpty)
      val mergeBase = explicitRef.orElse(
        git(base, "merge-base", "HEAD", "origin/main").map(_.trim).filter(_.nonEmpty)
      )
      val comparedTo = mergeBase.getOrElse {
        log.warn(
          s"Header check: no merge base with origin/main found (set $HeaderBaseRefEnv to override); " +
            "only considering uncommitted changes to .daml files"
        )
        "HEAD"
      }
      val modified = git(
        base,
        "diff",
        "--relative",
        "--name-only",
        "-z",
        "--diff-filter=ACMR",
        comparedTo,
        "--",
        "*.daml",
      ).getOrElse(sys.error(s"`git diff $comparedTo` failed in $base"))
      val untracked = git(
        base,
        "ls-files",
        "-z",
        "--others",
        "--exclude-standard",
        "--",
        "*.daml",
      ).getOrElse(sys.error(s"`git ls-files` failed in $base"))
      // Daml's own build output in `.daml` directories is never ours to header
      (paths(modified) ++ paths(untracked)).distinct
        .filterNot(inDir(_, ".daml"))
        .map(base / _)
        .filter(_.isFile)
    }

  lazy val ApacheDAHeaderSettings = Seq(
    headerLicense := ApacheDAHeaderLicense,
    headerSources / excludeFilter := HiddenFileFilter,
    headerResources / excludeFilter := HiddenFileFilter,
    Compile / headerSources ++= {
      val base = (Compile / baseDirectory).value
      val rstSources = gitFiles(base, "*.rst")(!_.startsWith("src/app_dev/api/"))
      changedDamlFiles(base, sLog.value) ++ rstSources
    },
    headerMappings := allHeaderMappings,
  )

  private def firstLinePattern(firstLinePattern: String) =
    s"""($firstLinePattern(?:\\s+))([\\S\\s]*)""".r

  // Settings for ts files with no empty line after the header, to make `npm prettier` happy
  lazy val TsHeaderSettings = Seq(
    headerLicense := ApacheDAHeaderLicense,
    headerSources / excludeFilter := HiddenFileFilter,
    headerResources / excludeFilter := HiddenFileFilter,
    Compile / headerSources ++= {
      val base = (Compile / baseDirectory).value
      gitFiles(base, "*.tsx", "*.ts", "*.js") { path =>
        val generatedOrVendored = inDir(path, "node_modules") || inDir(path, "daml.js")
        path.endsWith(".tsx") ||
        (path.endsWith(".ts") && !generatedOrVendored) ||
        (path.endsWith(".js") && !generatedOrVendored && !inDir(path, "lib") &&
          // shipped verbatim by msw (MIT), copied from node_modules/msw/lib on upgrades
          fileName(path) != "mockServiceWorker.js")
      }
    },
    headerMappings := allHeaderMappings,
    headerEmptyLine := false,
  )

  // Header settings for anything that's not otherwise processes by SBT
  // (to be included in the root Compile settings)
  lazy val OtherHeaderSettings = Seq(
    headerLicense := ApacheDAHeaderLicense,
    headerSources / excludeFilter := HiddenFileFilter,
    headerResources / excludeFilter := HiddenFileFilter,
    Compile / headerSources := {
      val base = (Compile / baseDirectory).value
      val notOurs = Seq("configs", "configs-private", "community", "node_modules")

      val pySources = gitFiles(base, "*.py")(path => !notOurs.exists(inDir(path, _)))

      val shSources = gitFiles(base, "*.sh") { path =>
        !(notOurs ++ Seq("target")).exists(inDir(path, _)) &&
        !path.split('/').dropRight(1).exists(_.endsWith("ts-client")) &&
        !fileName(path).startsWith("cmd-") &&
        fileName(path) != "example-script.sh"
      }

      val sbtScalaSources = gitFiles(base / "project", "*.scala")(_ => true)

      val mkSources = gitFiles(base, "*.mk")(_ => true)

      val helmSources = gitFiles(base / "cluster" / "helm", "*.yaml")(_ => true)

      pySources ++ shSources ++ sbtScalaSources ++ mkSources ++ helmSources
    },
    headerMappings := allHeaderMappings,
  )

  lazy val allHeaderMappings = Map(
    HeaderFileType.scala -> scalaCommentStyle,
    HeaderFileType.sh -> hashCommentStyle,
    HeaderFileType("py", Some(firstLinePattern("#!.*"))) -> hashCommentStyle,
    HeaderFileType("daml") -> dashCommentStyle,
    HeaderFileType("rst", Some(firstLinePattern(":.*:"))) -> dotCommentStyle,
    HeaderFileType("tsx") -> tsCommentStyle,
    HeaderFileType("ts") -> tsCommentStyle,
    HeaderFileType("js") -> tsCommentStyle,
    HeaderFileType("mk") -> hashCommentStyle,
    HeaderFileType("yaml") -> hashCommentStyle,
  )

  lazy val scalaCommentStyle = HeaderCommentStyle(
    new LineCommentCreator("//"),
    commentStartingWith("//"),
  )

  lazy val tsCommentStyle = HeaderCommentStyle(
    new LineCommentCreator("//", false),
    commentStartingWith("//"),
  )

  lazy val dashCommentStyle = HeaderCommentStyle(
    new LineCommentCreator("--"),
    commentStartingWith("--"),
  )

  lazy val dotCommentStyle = HeaderCommentStyle(
    new LineCommentCreator(s"..${System.lineSeparator()}  "),
    HeaderPattern.commentStartingWith(s"..${System.lineSeparator()}  "),
  )

  lazy val hashCommentStyle = HeaderCommentStyle(
    new LineCommentCreator("#"),
    commentStartingWith("#"),
  )

  // A comment creator that preserves existing comments at the beginning of the
  // file if they are not a copyright notice
  final class LineCommentCreator(linePrefix: String, headerEmptyLine: Boolean = true)
      extends CommentCreator {
    override def apply(text: String, existingText: Option[String]): String = {
      def prependWithLinePrefix(s: String) =
        s match {
          case "" => if (linePrefix.trim.nonEmpty) linePrefix else ""
          case line => s"$linePrefix $line"
        }

      val pattern = (s"(^${linePrefix} Copyright.*\\n${linePrefix} SPDX.*\\n)([\\s\\S]*)").r
      val existingCommentIfNotCopyright = existingText
        .map({
          case pattern(_, "\n") =>
            if (headerEmptyLine) { "" }
            else { "\n" }
          case pattern(_, "") => ""
          case pattern(_, comment) =>
            (if (headerEmptyLine) { "\n" }
             else { "" }) +
              "\n" + comment.trim
          case nonCopyright =>
            (if (headerEmptyLine) { "\n" }
             else { "" }) +
              "\n" + nonCopyright.trim
        })
        .getOrElse("")
      text.linesIterator.map(prependWithLinePrefix).mkString("\n") + existingCommentIfNotCopyright
    }
  }
}
