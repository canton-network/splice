// Copyright © Splice contributors

package org.lfdecentralizedtrust.splice.scan.store.db

import com.digitalasset.canton.lifecycle.CloseContext
import com.digitalasset.canton.logging.{NamedLoggerFactory, NamedLogging}
import com.digitalasset.canton.resource.DbStorage
import com.digitalasset.canton.tracing.TraceContext
import org.lfdecentralizedtrust.splice.store.db.DbKeyValueStore
import org.lfdecentralizedtrust.splice.util.FutureUnlessShutdownUtil.futureUnlessShutdownToFuture
import slick.dbio.{DBIO, DBIOAction, Effect, NoStream}
import slick.jdbc.{JdbcProfile, PostgresProfile}

import java.security.SecureRandom
import java.util.HexFormat
import scala.concurrent.{ExecutionContext, Future}

/** Empties a store that is ingested by an
  * [[org.lfdecentralizedtrust.splice.store.AdditionalIngestionSink]] and backfilled separately,
  * so that it is in the state it would be in on a freshly onboarded SV: no rows, and none of the
  * key value store entries that record where its ingestion started and how far its backfilling got.
  * Its ingestion then records where it starts again, and its backfilling fetches everything before
  * that from peers.
  *
  * This is a recovery tool for a store whose contents are wrong, e.g., because it was populated
  * from a source that turned out to be incomplete. It is deliberately not exposed over any API:
  * the operator asks for it by putting a token in the app configuration.
  *
  * The token is per store and per database, and the operator cannot know it without reading the
  * log of the very app they mean to reset: configuring anything else logs an error naming the
  * token that would work. That is what makes it hard to reset the wrong deployment, e.g., by
  * copying a value between nodes or by applying a shared configuration template. Resetting
  * replaces the token, so a configuration that is applied again later no longer matches and does
  * nothing. None of this is a security measure - the token is written to the log on purpose, and
  * anyone who can change the configuration of an app and read its log can do far worse. It only
  * guards against mistakes.
  *
  * Nothing here ever shuts the app down. A reset leaves a token in the configuration that no
  * longer matches, which is the normal state right after one, so treating a token that does not
  * match as fatal would take down every app that has just been reset.
  *
  * @param storeName how to call the store in logs, e.g., "votes store"
  * @param configKey the configuration key that holds the token, for the log messages
  * @param tokenKey  the key value store key that holds the token of this store
  * @param stateKeys the key value store keys to delete, i.e., everything the store records about
  *                  its own ingestion and backfilling, except [[tokenKey]]
  * @param deleteRows deletes the rows of this store, and only of this store, returning how many.
  *                   Must be a `delete` restricted to the store id and never a `truncate`: several
  *                   scan apps share one database in tests, and they share these tables.
  */
class BackfilledStoreReset(
    storage: DbStorage,
    kvStore: DbKeyValueStore,
    storeName: String,
    configKey: String,
    tokenKey: String,
    stateKeys: Seq[String],
    deleteRows: DBIOAction[Int, NoStream, Effect.All],
    override protected val loggerFactory: NamedLoggerFactory,
)(implicit ec: ExecutionContext, closeContext: CloseContext)
    extends NamedLogging {

  import BackfilledStoreReset.*

  private val profile: JdbcProfile = PostgresProfile

  /** Resets the store if `configuredToken` is the token of this store, and otherwise logs the
    * token that would reset it. Returns `None` if no token is configured, i.e., if the operator
    * is not asking for anything.
    *
    * Called again whenever the ingestion of the store restarts. That is harmless: the first call
    * replaces the token, so every later one takes the mismatch branch.
    */
  def resetIfRequested(
      configuredToken: Option[String]
  )(implicit tc: TraceContext): Future[Option[Outcome]] =
    configuredToken match {
      case None => Future.successful(None)
      case Some(configured) =>
        currentToken().flatMap { current =>
          if (configured == current) applyReset().map(token => Some(Applied(token)))
          else {
            logger.error(
              s"The configured $configKey does not reset the $storeName of this app, and nothing was " +
                s"reset. If you did mean to reset it, and to lose all of its data until it has been " +
                s"backfilled again, set $configKey = $current and restart this app. Make sure you are " +
                s"changing the configuration of the app whose log this is: the value above resets this " +
                s"app and no other. If you did not mean to reset anything, remove $configKey from the " +
                s"configuration."
            )
            Future.successful(Some(Mismatch(current)))
          }
        }
    }

  /** The token that resets this store, generating one if it has none yet. A store that is never
    * reset never gets one.
    */
  private def currentToken()(implicit tc: TraceContext): Future[String] =
    for {
      _ <- kvStore.setValueIfNotExists(tokenKey, newToken())
      stored <- kvStore.readValueAndLogOnDecodingFailure[String](tokenKey).value
    } yield stored.getOrElse(
      // Only if the row is deleted between the two statements, which nothing does.
      throw new IllegalStateException(s"$tokenKey was not stored")
    )

  /** Deletes the rows and the recorded state of the store and replaces its token, all in one
    * transaction, so that the token is replaced if and only if the store was reset.
    */
  private def applyReset()(implicit tc: TraceContext): Future[String] = {
    import profile.api.jdbcActionExtensionMethods
    val nextToken = newToken()
    val action = deleteRows.flatMap { deleted =>
      DBIO
        .seq(stateKeys.map(kvStore.deleteKeyAction)*)
        .andThen(kvStore.setValueAction(tokenKey, nextToken))
        .map(_ => deleted)
    }
    futureUnlessShutdownToFuture(
      storage.queryAndUpdate(action.transactionally, "BackfilledStoreReset.applyReset")
    )
      .map { deleted =>
        logger.warn(
          s"Reset the $storeName of this app as requested by $configKey: deleted $deleted rows and " +
            s"the keys ${stateKeys.mkString(", ")}. It is now in the state it would be in on a freshly " +
            s"onboarded SV, and is being backfilled from peers; until that is done it serves no data. " +
            s"$configKey no longer matches this app and can be removed from the configuration."
        )
        nextToken
      }
  }
}

object BackfilledStoreReset {

  sealed trait Outcome extends Product with Serializable

  /** The store was reset, and `newToken` is the token that would reset it again. */
  final case class Applied(newToken: String) extends Outcome

  /** Nothing was reset, because the configured token is not the one of this store.
    * `currentToken` is the token that would reset it.
    */
  final case class Mismatch(currentToken: String) extends Outcome

  private val random = new SecureRandom()

  private def newToken(): String = {
    val bytes = new Array[Byte](16)
    random.nextBytes(bytes)
    HexFormat.of().formatHex(bytes)
  }
}
