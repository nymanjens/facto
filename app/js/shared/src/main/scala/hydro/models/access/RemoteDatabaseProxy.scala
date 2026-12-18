package hydro.models.access

import hydro.models.modification.EntityModification
import hydro.models.modification.EntityType
import hydro.models.Entity

import scala.collection.immutable.Seq
import scala.concurrent.Future

/** Proxy for the server-side database. */
trait RemoteDatabaseProxy {
  def queryExecutor[E <: Entity: EntityType](): DbQueryExecutor.Async[E]

  def pendingModifications(): Future[Seq[EntityModification]]

  def persistEntityModifications(modifications: Seq[EntityModification]): PersistEntityModificationsResponse

  /**
   * Start listening for entity modifications.
   *
   * Upon receiving any modifications, the given listener should be invoked.
   */
  def startCheckingForModifiedEntityUpdates(
      maybeNewEntityModificationsListener: Seq[EntityModification] => Future[Unit]
  ): Unit

  def clearLocalDatabase(): Future[Unit]

  /**
   * If there is a local database, this future completes when it's finished loading. Otherwise, this future never
   * completes.
   */
  def localDatabaseReadyFuture: Future[Unit]

  def registerPendingModificationsListener(listener: PendingModificationsListener): Unit

  /**
   * Registers a callback invoked when modifications are acknowledged as persisted by the server HTTP API.
   * The boolean argument indicates whether listeners should be notified (false when the caller's own
   * `queryReflectsModificationsFuture` will immediately notify listeners).
   */
  def registerPendingModificationsAcknowledgedListener(
      listener: (Seq[EntityModification], Boolean) => Future[Unit]
  ): Unit

  /**
   * Sends any pending modifications stored in the local database to the server via the serialized
   * persistence pipeline, clearing them upon HTTP acknowledgement.
   */
  def retryPendingModifications(): Future[Unit]

  case class PersistEntityModificationsResponse(
      queryReflectsModificationsFuture: Future[Unit],
      completelyDoneFuture: Future[Unit],
  )
}
