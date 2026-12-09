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
import de.heikoseeberger.sbtheader.HeaderPlugin.autoImport.{
  headerCreate,
  headerResources,
  headerSources,
}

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

  private def git(dir: File, args: String*): String =
    BuildUtil.runCommandOptionalLog(Seq("git", "-C", dir.getAbsolutePath) ++ args)

  // Splits the output of a `git ... -z` command into its NUL-separated entries.
  private def nulSeparated(output: String): Seq[String] =
    output.split('\u0000').toSeq.filter(_.nonEmpty)

  // `git ls-files`: tracked and untracked (but not ignored) files below `dir`, or only the
  // untracked ones.
  private def gitLsFiles(dir: File, onlyUntracked: Boolean, pathspecs: String*): Seq[String] = {
    val tracked = if (onlyUntracked) Seq.empty else Seq("--cached") // tracked files
    nulSeparated(
      git(
        dir,
        Seq(
          "ls-files",
          "-z", // NUL-separated output, so unusual file names are not quoted
          "--others", // untracked files ...
          "--exclude-standard", // ... unless they are ignored via .gitignore
        ) ++ tracked ++ Seq(
          "--" // everything after this is a pathspec, not an option
        ) ++ pathspecs: _*
      )
    )
  }

  // `git diff`: files below `dir` that were added, copied, modified or renamed between
  // `comparedTo` and the working tree.
  private def gitDiff(dir: File, comparedTo: String, pathspecs: String*): Seq[String] =
    nulSeparated(
      git(
        dir,
        Seq(
          "diff",
          "--relative", // paths relative to `dir` instead of the repository root
          "--name-only", // only list file names, not the changes
          "-z", // NUL-separated output, so unusual file names are not quoted
          "--diff-filter=ACMR", // added, copied, modified and renamed files (not deleted ones)
          comparedTo, // compare the working tree (incl. uncommitted changes) to this commit
          "--", // everything after this is a pathspec, not an option
        ) ++ pathspecs: _*
      )
    )

  // `git merge-base`: the best common ancestor of two commits, if there is one.
  private def gitMergeBase(dir: File, commit1: String, commit2: String): Option[String] =
    scala.util.Try(git(dir, "merge-base", commit1, commit2).trim).toOption.filter(_.nonEmpty)

  private def fileName(path: String): String = path.substring(path.lastIndexOf('/') + 1)

  // Is `path` below a directory called `dirName`, at any depth?
  private def inDir(path: String, dirName: String): Boolean =
    path.split('/').dropRight(1).contains(dirName)

  private def existingFiles(base: File, paths: Seq[String]): Seq[File] =
    paths.map(base / _).filter(_.isFile)

  // Lists files with `git ls-files` instead of `base ** "*.ext"` walks, which crawl node_modules,
  // target and canton/. `keep` gets paths relative to `base`, with '/' as separator.
  private def filesMatching(base: File, pathspecs: String*)(keep: String => Boolean): Seq[File] =
    if (!base.isDirectory) Seq.empty
    else
      existingFiles(
        base,
        gitLsFiles(base, onlyUntracked = false, pathspecs: _*).distinct.filter(keep),
      )

  // Header changes alter a dar, so `.daml` files only get the new header when they are modified
  // anyway. Hence only `.daml` files new or changed since the merge base with `origin/main` are
  // included.
  private def changedDamlFiles(base: File, log: Logger): Seq[File] =
    // projects without any `.daml` files need no comparison (and must not warn about its base)
    if (filesMatching(base, "*.daml")(!inDir(_, ".daml")).isEmpty) Seq.empty
    else {
      val comparedTo = gitMergeBase(base, "HEAD", "origin/main").getOrElse {
        log.warn("No merge base with origin/main found; only checking uncommitted .daml changes")
        "HEAD"
      }
      val modified = gitDiff(base, comparedTo, "*.daml")
      val untracked = gitLsFiles(base, onlyUntracked = true, "*.daml")
      existingFiles(
        base,
        (modified ++ untracked).distinct.filterNot(inDir(_, ".daml")), // Daml compiler output
      )
    }

  // `headerCreateFiles <paths...>`: like `headerCreate`, but only for the given files (relative to
  // the build root or absolute). The restriction is applied to a copy of the state, so it does not
  // stick to the sbt session.
  val headerCreateFilesCommand: Command =
    Command.args("headerCreateFiles", "<files>") { (state, args) =>
      val extract = Project.extract(state)
      val root = extract.get(ThisBuild / baseDirectory).toPath
      val wanted = args.map(root.resolve(_).toAbsolutePath.normalize).toSet
      def onlyWanted(files: Seq[File]): Seq[File] =
        files.filter(f => wanted(f.toPath.toAbsolutePath.normalize))
      def isDefined(key: Scoped): Boolean =
        extract.structure.data.get(key.scope, key.key).isDefined

      val projectConfigs = for {
        ref <- extract.structure.allProjectRefs
        config <- Seq(Compile, Test)
        if isDefined(ref / config / headerCreate) &&
          extract.get(ref / config / headerLicense).isDefined // else headerCreate fails
      } yield (ref, config)
      val restrictions = for {
        (ref, config) <- projectConfigs
        restriction <- Seq(
          ref / config / headerSources ~= onlyWanted,
          ref / config / headerResources ~= onlyWanted,
        )
      } yield restriction

      val restrictedState = extract.appendWithoutSession(restrictions, state)
      val restrictedExtract = Project.extract(restrictedState)
      projectConfigs.foreach { case (ref, config) =>
        restrictedExtract.runTask(ref / config / headerCreate, restrictedState)
      }
      state
    }

  lazy val ApacheDAHeaderSettings = Seq(
    headerLicense := ApacheDAHeaderLicense,
    headerSources / excludeFilter := HiddenFileFilter,
    headerResources / excludeFilter := HiddenFileFilter,
    Compile / headerSources ++= {
      val base = (Compile / baseDirectory).value
      val rstSources = filesMatching(base, "*.rst")(!_.startsWith("src/app_dev/api/"))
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
      filesMatching(base, "*.tsx", "*.ts", "*.js") { path =>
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

      val pySources = filesMatching(base, "*.py")(path => !notOurs.exists(inDir(path, _)))

      val shSources = filesMatching(base, "*.sh") { path =>
        !(notOurs ++ Seq("target")).exists(inDir(path, _)) &&
        !path.split('/').dropRight(1).exists(_.endsWith("ts-client")) &&
        !fileName(path).startsWith("cmd-") &&
        fileName(path) != "example-script.sh"
      }

      val sbtScalaSources = filesMatching(base / "project", "*.scala")(_ => true)

      val mkSources = filesMatching(base, "*.mk")(_ => true)

      val helmSources = filesMatching(base / "cluster" / "helm", "*.yaml")(_ => true)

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
