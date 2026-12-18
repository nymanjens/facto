package hydro.models.access

import scala.concurrent.duration._
import hydro.common.time.JavaTimeImplicits._

import java.time.Duration
import app.api.ScalaJsApi.GetInitialDataResponse
import app.api.ScalaJsApiClient
import hydro.models.modification.EntityModification
import hydro.models.modification.EntityType
import app.models.modification.EntityTypes
import app.AppVersion
import hydro.common.JsLoggingUtils.logFailure
import hydro.common.SerializingTaskQueue
import hydro.common.time.Clock
import hydro.common.GuavaReplacement
import hydro.models.Entity
import hydro.models.access.SingletonKey.NextUpdateTokenKey
import hydro.models.access.SingletonKey.VersionKey
import hydro.models.access.SingletonKey.DbStatusKey
import hydro.models.access.SingletonKey.DbStatus
import org.scalajs.dom.console

import scala.async.Async.async
import scala.async.Async.await
import scala.collection.immutable.Seq
import scala.collection.mutable
import scala.concurrent.Future
import scala.concurrent.Promise
import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue
import scala.scalajs.js

/** RemoteDatabaseProxy implementation that queries the remote back-end directly until LocalDatabase is ready */
final class HybridRemoteDatabaseProxy(futureLocalDatabase: FutureLocalDatabase)(implicit
    apiClient: ScalaJsApiClient,
    getInitialDataResponse: GetInitialDataResponse,
    hydroPushSocketClientFactory: HydroPushSocketClientFactory,
    entitySyncLogic: EntitySyncLogic,
) extends RemoteDatabaseProxy {

  private val persistQueue: SerializingTaskQueue = SerializingTaskQueue.create()
  private val pendingModificationsAcknowledgedListeners
      : mutable.Buffer[(Seq[EntityModification], Boolean) => Future[Unit]] =
    mutable.Buffer()

  override def queryExecutor[E <: Entity: EntityType]() = {
    new DbQueryExecutor.Async[E] {
      override def data(dbQuery: DbQuery[E]) =
        execute(dbQuery, apiClientCall = apiClient.executeDataQuery, localDatabaseCall = _ data _)

      override def count(dbQuery: DbQuery[E]) =
        execute(dbQuery, apiClientCall = apiClient.executeCountQuery, localDatabaseCall = _ count _)

      private def execute[R](
          dbQuery: DbQuery[E],
          apiClientCall: DbQuery[E] => Future[R],
          localDatabaseCall: (DbQueryExecutor.Async[E], DbQuery[E]) => Future[R],
      ): Future[R] = {
        futureLocalDatabase.option() match {
          case None =>
            hybridCall(dbQuery, apiClientCall, localDatabaseCall)

          case Some(localDatabase) =>
            async {
              if (await(entitySyncLogic.canBeExecutedLocally(dbQuery, localDatabase))) {
                await(localDatabaseCall(localDatabase.queryExecutor(), dbQuery))
              } else {
                await(apiClientCall(dbQuery))
              }
            }
        }
      }

      private def hybridCall[R](
          dbQuery: DbQuery[E],
          apiClientCall: DbQuery[E] => Future[R],
          localDatabaseCall: (DbQueryExecutor.Async[E], DbQuery[E]) => Future[R],
      ): Future[R] = {
        val resultPromise = Promise[R]()

        for (seq <- logFailure(apiClientCall(dbQuery))) {
          resultPromise.trySuccess(seq)
        }

        for {
          localDatabase <- futureLocalDatabase.future()
          canBeExecutedLocally <- entitySyncLogic.canBeExecutedLocally(dbQuery, localDatabase)
          if canBeExecutedLocally && !resultPromise.isCompleted
          seq <- logFailure(localDatabaseCall(localDatabase.queryExecutor(), dbQuery))
        } resultPromise.trySuccess(seq)

        resultPromise.future
      }
    }
  }

  override def pendingModifications(): Future[Seq[EntityModification]] = async {
    val localDatabase =
      await(futureLocalDatabase.future()) // "Pending modifications" make no sense without a local database
    await(localDatabase.pendingModifications())
  }

  override def persistEntityModifications(modifications: Seq[EntityModification]) = {

    futureLocalDatabase.option() match {
      case None =>
        var serverPersisted: Boolean = false
        var pendingAddedToLocalDb: Option[(LocalDatabase, Future[Unit])] = None
        val serverUpdated = persistQueue.schedule {
          async {
            await(
              apiClient.persistEntityModifications(
                modifications,
                waitUntilQueryReflectsModifications = true,
              )
            )
            serverPersisted = true
            pendingAddedToLocalDb match {
              case Some((localDatabase, addFuture)) =>
                await(addFuture)
                await(localDatabase.removePendingModifications(modifications).map(_ => (): Unit))
                await(notifyPendingModificationsAcknowledged(modifications, notifyListeners = false))
                await(localDatabase.save())
              case None =>
                await(notifyPendingModificationsAcknowledged(modifications, notifyListeners = false))
            }
          }
        }

        // Apply changes to local database as soon as it finishes loading without blocking on an in-flight
        // server call. If the server has not yet acknowledged the edit, mark it pending locally so it is
        // persisted across tab closes; `serverUpdated` removes it once acknowledged.
        futureLocalDatabase.scheduleUpdateAtEnd(localDatabase =>
          async {
            await(entitySyncLogic.handleEntityModificationUpdate(modifications, localDatabase))
            if (!serverPersisted) {
              val addFuture = localDatabase.addPendingModifications(modifications).map(_ => (): Unit)
              pendingAddedToLocalDb = Some((localDatabase, addFuture))
              await(addFuture)
            }
            await(localDatabase.save())
          }
        )
        PersistEntityModificationsResponse(
          queryReflectsModificationsFuture = serverUpdated,
          completelyDoneFuture = serverUpdated,
        )

      case Some(localDatabase) =>
        val queryReflectsModifications = async {
          await(entitySyncLogic.handleEntityModificationUpdate(modifications, localDatabase))
          await(localDatabase.addPendingModifications(modifications))
          (): Unit
        }
        val savedLocally = async {
          await(queryReflectsModifications)
          await(localDatabase.save())
        }
        val serverResponded = async {
          // Ensure `modifications` are recorded in `localDatabase.pendingModifications` before reading and
          // sending them to the server.
          await(queryReflectsModifications)
          await(sendAndAckPendingModifications(localDatabase))
        }
        val completelyDone = async {
          await(savedLocally)
          await(serverResponded)
        }
        PersistEntityModificationsResponse(
          queryReflectsModificationsFuture = queryReflectsModifications,
          completelyDoneFuture = completelyDone,
        )
    }
  }

  override def retryPendingModifications(): Future[Unit] = {
    futureLocalDatabase.option() match {
      case None                => Future.successful((): Unit)
      case Some(localDatabase) => sendAndAckPendingModifications(localDatabase)
    }
  }

  override def startCheckingForModifiedEntityUpdates(
      maybeNewEntityModificationsListener: Seq[EntityModification] => Future[Unit]
  ): Unit = {
    val temporaryPushClient = hydroPushSocketClientFactory.createClient(
      name = "HydroPushSocket[temporary]",
      updateToken = getInitialDataResponse.nextUpdateToken,
      onMessageReceived = modificationsWithToken =>
        async {
          val modifications = modificationsWithToken.modifications
          console.log(s"  [temporary push client] ${modifications.size} remote modifications received")
          await(maybeNewEntityModificationsListener(modifications))
        },
    )

    // Adding at start here because old modifications were already reflected in API lookups
    futureLocalDatabase.scheduleUpdateAtStart(localDatabase =>
      async {
        val storedUpdateToken = await(localDatabase.getSingletonValue(NextUpdateTokenKey).map(_.get))
        temporaryPushClient.close()

        val permanentPushClient = hydroPushSocketClientFactory.createClient(
          name = "HydroPushSocket[permanent]",
          updateToken = storedUpdateToken,
          onMessageReceived = modificationsWithToken =>
            async {
              val modifications = modificationsWithToken.modifications
              console.log(s"  [permanent push client] ${modifications.size} remote modifications received")
              if (modifications.nonEmpty) {
                await(entitySyncLogic.handleEntityModificationUpdate(modifications, localDatabase))
                await(localDatabase.removePendingModifications(modifications).map(_ => (): Unit))
                await(
                  localDatabase
                    .setSingletonValue(NextUpdateTokenKey, modificationsWithToken.nextUpdateToken)
                    .map(_ => (): Unit)
                )
              }
              await(maybeNewEntityModificationsListener(modifications))
              if (modifications.nonEmpty) {
                await(localDatabase.save())
              }
            },
        )
        await(permanentPushClient.firstMessageWasProcessedFuture)
      }
    )
  }

  override def clearLocalDatabase(): Future[Unit] = {
    val clearFuture = async {
      val localDatabase = await(futureLocalDatabase.future(safe = false, includesLatestUpdates = false))
      await(localDatabase.resetAndInitialize())
      await(localDatabase.save())
    }
    clearFuture.recover { case t: Throwable =>
      console.log(s"  Could not clear local database: $t")
      t.printStackTrace()
      // Fall back to successful future
      (): Unit
    }
  }

  override def localDatabaseReadyFuture: Future[Unit] = futureLocalDatabase.future().map(_ => (): Unit)

  override def registerPendingModificationsListener(listener: PendingModificationsListener): Unit = {
    futureLocalDatabase.scheduleUpdateAtStart(db =>
      Future.successful(db.registerPendingModificationsListener(listener))
    )
  }

  override def registerPendingModificationsAcknowledgedListener(
      listener: (Seq[EntityModification], Boolean) => Future[Unit]
  ): Unit = {
    pendingModificationsAcknowledgedListeners += listener
  }

  private def sendAndAckPendingModifications(localDatabase: LocalDatabase): Future[Unit] =
    persistQueue.schedule {
      async {
        // Send all currently pending modifications in causal order. If an earlier call failed, this ensures
        // modification A is still sent before modification B.
        val pendingModifications = await(localDatabase.pendingModifications())
        if (pendingModifications.nonEmpty) {
          await(
            apiClient.persistEntityModifications(
              pendingModifications,
              waitUntilQueryReflectsModifications = true,
            )
          )
          // Clear acknowledged modifications immediately on HTTP 200 OK so eclipsed/deduplicated
          // modifications that the server does not echo over the push socket can never wedge pending state.
          await(localDatabase.removePendingModifications(pendingModifications).map(_ => (): Unit))
          await(notifyPendingModificationsAcknowledged(pendingModifications, notifyListeners = true))
          await(localDatabase.save())
        }
      }
    }

  private def notifyPendingModificationsAcknowledged(
      modifications: Seq[EntityModification],
      notifyListeners: Boolean,
  ): Future[Unit] = {
    Future
      .sequence(pendingModificationsAcknowledgedListeners.toVector.map(_(modifications, notifyListeners)))
      .map(_ => (): Unit)
  }
}

object HybridRemoteDatabaseProxy {
  private val maxTimeToPopulate: Duration = Duration.ofMinutes(8)

  def create(localDatabase: Future[LocalDatabase])(implicit
      apiClient: ScalaJsApiClient,
      clock: Clock,
      getInitialDataResponse: GetInitialDataResponse,
      hydroPushSocketClientFactory: HydroPushSocketClientFactory,
      entitySyncLogic: EntitySyncLogic,
  ): HybridRemoteDatabaseProxy = {
    new HybridRemoteDatabaseProxy(new FutureLocalDatabase(async {
      val db = await(localDatabase)

      // Start with attempt to get mandate, because this could be the only instance and thus responsible for
      // checking the database existence and version
      var dbStatusReadyResult: DbStatusBecomesReadyResult =
        DbStatusBecomesReadyResult.ThisInstanceIsResponsibleForDbReset

      while (dbStatusReadyResult == DbStatusBecomesReadyResult.ThisInstanceIsResponsibleForDbReset) {
        val hasMandateToResetAndPopulate = await(maybeGetMandateToResetAndPopulate(db))
        if (hasMandateToResetAndPopulate) {
          await(resetAndPopulateDb(db))
          dbStatusReadyResult = DbStatusBecomesReadyResult.DbReady
        } else {
          dbStatusReadyResult = await(dbStatusBecomesReadyFuture(db))
        }
      }

      db
    }))
  }

  private def maybeGetMandateToResetAndPopulate(db: LocalDatabase)(implicit clock: Clock): Future[Boolean] =
    async {
      val emptyAndMandateToPopulate =
        await(db.addSingletonValueIfNew(DbStatusKey, DbStatus.Populating(startTime = clock.nowInstant)))

      if (emptyAndMandateToPopulate) {
        console.log(s"  Database is empty and this instance will populate it")
        true
      } else {
        await(db.getSingletonValue(DbStatusKey)) match {
          case None =>
            throw new AssertionError(
              "This should be impossible because a mandate should result in an" +
                "atomic reset and re-addition of the DbStatusKey"
            )

          case Some(existingValue @ DbStatus.Populating(startTime))
              if startTime < (clock.nowInstant - maxTimeToPopulate) =>
            console.log(
              s"  Database was being reset and populated by another instance, but that instance started " +
                s"more than $maxTimeToPopulate ago, which probably means it stopped prematurely"
            )
            val mandateToFix = await(
              db.setSingletonValue(
                DbStatusKey,
                DbStatus.Populating(startTime = clock.nowInstant),
                abortUnlessExistingValueEquals = existingValue,
              )
            )
            if (mandateToFix) {
              console.log("  Got mandate to fix this")
              true
            } else {
              console.log("  Other instance got mandate to fix this")
              false
            }

          case Some(DbStatus.Populating(_)) =>
            console.log(
              s"  Database is being reset and populated by another instance, will wait for that one to finish"
            )
            false

          case Some(existingValue @ DbStatus.Ready) =>
            val dbVersionOption = await(db.getSingletonValue(VersionKey))
            if (dbVersionOption != Some(AppVersion.localDatabaseAndEntityVersion)) {
              console.log(
                s"  The database version ${dbVersionOption getOrElse "<empty>"} no longer matches " +
                  s"the newest version ${AppVersion.localDatabaseAndEntityVersion}"
              )
              val mandateToFix = await(
                db.setSingletonValue(
                  DbStatusKey,
                  DbStatus.Populating(startTime = clock.nowInstant),
                  abortUnlessExistingValueEquals = existingValue,
                )
              )
              if (mandateToFix) {
                console.log("  Got mandate to fix this")
                true
              } else {
                console.log("  Other instance got mandate to fix this")
                false
              }
            } else {
              console.log(s"  Database was loaded successfully. No need for a full repopulation.")
              false
            }
        }
      }
    }

  private def resetAndPopulateDb(db: LocalDatabase)(implicit
      apiClient: ScalaJsApiClient,
      clock: Clock,
      entitySyncLogic: EntitySyncLogic,
  ): Future[Unit] = async {
    val startTime = GuavaReplacement.Stopwatch.createStarted()
    console.log(s"  Populating database...")

    // Reset database
    await(
      db.resetAndInitialize(
        alsoSetSingleton = (DbStatusKey, DbStatus.Populating(startTime = clock.nowInstant))
      )
    )

    // Set version
    await(db.setSingletonValue(VersionKey, AppVersion.localDatabaseAndEntityVersion))

    // Populate with entities
    val nextUpdateToken = await(entitySyncLogic.populateLocalDatabaseAndGetUpdateToken(db))
    await(db.setSingletonValue(NextUpdateTokenKey, nextUpdateToken))

    // Mark as ready, this has to be done before the save because otherwise it's not stored if the
    // worker is killed.
    await(db.setSingletonValue(DbStatusKey, DbStatus.Ready))

    // Await because we don't want to save unpersisted modifications that can be made as soon as
    // the database becomes valid.
    await(db.save())

    console.log(s"  Population done after ${startTime.elapsed}!")
  }

  private def dbStatusBecomesReadyFuture(db: LocalDatabase)(implicit
      clock: Clock
  ): Future[DbStatusBecomesReadyResult] = {
    val promise: Promise[DbStatusBecomesReadyResult] = Promise()

    def singleIteration(): Unit = {
      db.getSingletonValue(DbStatusKey).foreach {
        case None =>
          promise.failure(
            new AssertionError(
              "This should be impossible because a mandate should result in an" +
                "atomic reset and re-addition of the DbStatusKey"
            )
          )
        case Some(DbStatus.Populating(startTime)) if startTime < (clock.nowInstant - maxTimeToPopulate) =>
          promise.success(DbStatusBecomesReadyResult.ThisInstanceIsResponsibleForDbReset)
        case Some(DbStatus.Populating(_)) =>
          js.timers.setTimeout(500.milliseconds)(singleIteration())
        case Some(DbStatus.Ready) =>
          promise.success(DbStatusBecomesReadyResult.DbReady)
      }
    }
    singleIteration()

    promise.future
  }

  sealed trait DbStatusBecomesReadyResult
  object DbStatusBecomesReadyResult {
    object DbReady extends DbStatusBecomesReadyResult
    object ThisInstanceIsResponsibleForDbReset extends DbStatusBecomesReadyResult
  }
}
