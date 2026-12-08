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

  // Commit that changed `.daml` files are compared against; set it on shallow clones (CI),
  // which have no `origin/main`.
  val HeaderBaseRefEnv = "HEADER_BASE_REF"

  // Runs git in `dir` and returns its NUL-separated output (see `-z` below) as a list of paths.
  private def gitPaths(dir: File, args: String*): Seq[String] =
    BuildUtil
      .runCommandOptionalLog(Seq("git", "-C", dir.getAbsolutePath) ++ args)
      .split('\u0000')
      .toSeq
      .filter(_.nonEmpty)

  private def fileName(path: String): String = path.substring(path.lastIndexOf('/') + 1)

  // Is `path` below a directory called `dirName`, at any depth?
  private def inDir(path: String, dirName: String): Boolean =
    path.split('/').dropRight(1).contains(dirName)

  // Lists files with `git ls-files` instead of `base ** "*.ext"` walks, which crawl node_modules,
  // target and canton/. `keep` gets paths relative to `base`, with '/' as separator.
  private def gitFiles(base: File, pathspecs: String*)(keep: String => Boolean): Seq[File] =
    if (!base.isDirectory) Seq.empty
    else
      gitPaths(
        base,
        Seq(
          "ls-files",
          "-z", // NUL-separated output, so unusual file names are not quoted
          "--cached", // tracked files
          "--others", // plus untracked files ...
          "--exclude-standard", // ... unless they are ignored via .gitignore
          "--",
        ) ++ pathspecs: _*
      ).distinct.filter(keep).map(base / _).filter(_.isFile)

  // Header changes alter a dar, so `.daml` files only get the new header when they are modified
  // anyway. Hence only `.daml` files new or changed since the merge base with `origin/main`
  // (or `$HEADER_BASE_REF`) are included.
  private def changedDamlFiles(base: File, log: Logger): Seq[File] =
    if (!base.isDirectory) Seq.empty
    else {
      val comparedTo = sys.env
        .get(HeaderBaseRefEnv)
        .filter(_.nonEmpty)
        .orElse(
          scala.util
            .Try(gitPaths(base, "merge-base", "HEAD", "origin/main").headOption)
            .toOption
            .flatten
        )
        .map(_.trim)
        .getOrElse {
          log.warn(
            s"No merge base with origin/main found (set $HeaderBaseRefEnv); " +
              "only checking uncommitted .daml changes"
          )
          "HEAD"
        }
      val modified = gitPaths(
        base,
        "diff",
        "--relative", // paths relative to `base` instead of the repository root
        "--name-only", // only list file names
        "-z",
        "--diff-filter=ACMR", // added, copied, modified and renamed files (not deleted ones)
        comparedTo, // compares the working tree (incl. uncommitted changes) to this commit
        "--",
        "*.daml",
      )
      val untracked = gitPaths(
        base,
        "ls-files",
        "-z",
        "--others",
        "--exclude-standard",
        "--",
        "*.daml",
      )
      (modified ++ untracked).distinct
        .filterNot(inDir(_, ".daml")) // build output of the Daml compiler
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
