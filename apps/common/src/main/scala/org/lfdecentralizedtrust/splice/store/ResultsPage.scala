// Copyright © Splice contributors

package org.lfdecentralizedtrust.splice.store

case class ResultsPage[R](resultsInPage: Seq[R], nextPageToken: Option[Long]) {
  def mapResultsInPage[M](f: R => M): ResultsPage[M] =
    ResultsPage(resultsInPage.map(f), nextPageToken)
}
