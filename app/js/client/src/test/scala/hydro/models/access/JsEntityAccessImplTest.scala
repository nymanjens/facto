package hydro.models.access

import app.common.testing.FakeScalaJsApiClient
import app.common.testing.TestModule
import app.common.testing.TestObjects._
import app.models.modification.EntityTypes
import hydro.models.modification.EntityModification
import hydro.models.modification.EntityType
import app.models.user.User
import hydro.common.testing.Awaiter
import hydro.common.testing.ModificationsBuffer
import hydro.common.testing.FakeLocalDatabase
import hydro.common.time.Clock
import hydro.models.Entity
import utest._

import scala.async.Async.async
import scala.async.Async.await
import scala.collection.immutable.Seq
import scala.collection.mutable
import scala.concurrent.Future
import scala.concurrent.Promise
import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue
import scala.scalajs.js

object JsEntityAccessImplTest extends TestSuite {

  override def tests = TestSuite {
    implicit val fakeApiClient: FakeScalaJsApiClient = new FakeScalaJsApiClient()
    implicit val fakeClock: Clock = new TestModule().fakeClock
    implicit val entitySyncLogic: EntitySyncLogic = new EntitySyncLogic.FullySynced(EntityTypes.all)
    implicit val getInitialDataResponse = testGetInitialDataResponse
    implicit val hydroPushSocketClientFactory: HydroPushSocketClientFactory =
      new HydroPushSocketClientFactory
    val fakeLocalDatabase: FakeLocalDatabase = new FakeLocalDatabase()
    val localDatabasePromise: Promise[LocalDatabase] = Promise()
    implicit val remoteDatabaseProxy: HybridRemoteDatabaseProxy =
      HybridRemoteDatabaseProxy.create(localDatabasePromise.future)
    val entityAccess = new JsEntityAccessImpl()

    "Fake local database not yet loaded" - {
      "newQuery" - async {
        fakeApiClient.addEntities(testUser)

        await(entityAccess.newQuery[User]().data()) ==> Seq(testUser)
      }

      "persistModifications()" - async {
        await(entityAccess.persistModifications(Seq(testModification)))

        fakeApiClient.allModifications ==> Seq(testModification)
      }

      "persistModifications(): calls listeners" - async {
        val listener = new FakeProxyListener()
        entityAccess.registerListener(listener)

        await(entityAccess.persistModifications(Seq(testModification)))

        listener.modifications ==> Seq(Seq(testModification))
      }
    }

    "Fake local database loaded" - {
      "loads initial data if db is empty" - async {
        await(
          fakeApiClient.persistEntityModifications(
            Seq(testModification),
            waitUntilQueryReflectsModifications = true,
          )
        )
        localDatabasePromise.success(fakeLocalDatabase)
        await(remoteDatabaseProxy.localDatabaseReadyFuture)

        fakeLocalDatabase.allModifications ==> Seq(testModification)
      }

      "loads initial data if db is non-empty but has wrong version" - async {
        fakeLocalDatabase.applyModifications(Seq(testModificationA))
        fakeApiClient.persistEntityModifications(
          Seq(testModificationB),
          waitUntilQueryReflectsModifications = true,
        )
        localDatabasePromise.success(fakeLocalDatabase)
        await(Awaiter.expectEventually.complete(remoteDatabaseProxy.localDatabaseReadyFuture))

        fakeLocalDatabase.allModifications ==> Seq(testModificationB)
      }

      "does not load initial data if db is non-empty with right version" - async {
        fakeApiClient.persistEntityModifications(
          Seq(testModificationA),
          waitUntilQueryReflectsModifications = true,
        )

        val entityAccess1 = {
          implicit val remoteDatabaseProxy =
            HybridRemoteDatabaseProxy.create(Future.successful(fakeLocalDatabase))
          await(Awaiter.expectEventually.complete(remoteDatabaseProxy.localDatabaseReadyFuture))
          new JsEntityAccessImpl()
        }

        fakeApiClient.persistEntityModifications(
          Seq(testModificationB),
          waitUntilQueryReflectsModifications = true,
        )

        val entityAccess2 = {
          implicit val remoteDatabaseProxy =
            HybridRemoteDatabaseProxy.create(Future.successful(fakeLocalDatabase))
          await(Awaiter.expectEventually.complete(remoteDatabaseProxy.localDatabaseReadyFuture))
          new JsEntityAccessImpl()
        }

        fakeLocalDatabase.allModifications ==> Seq(testModificationA)
      }

      "startup edit before localDatabase loads does not wedge pendingModifications" - async {
        await(entityAccess.persistModifications(Seq(testModification)))
        entityAccess.pendingModifications.modifications ==> Seq()

        localDatabasePromise.success(fakeLocalDatabase)
        await(remoteDatabaseProxy.localDatabaseReadyFuture)

        await(fakeLocalDatabase.pendingModifications()) ==> Seq()
        entityAccess.pendingModifications.modifications ==> Seq()
      }

      "in-flight startup edit does not block localDatabase loading and clears once server acknowledges" - async {
        val persistGate = Promise[Unit]()
        fakeApiClient.setPersistGate(Some(persistGate.future))

        val persistFuture = entityAccess.persistModifications(Seq(testModification))
        localDatabasePromise.success(fakeLocalDatabase)

        // LocalDatabase must become ready immediately without waiting for the in-flight server POST
        await(remoteDatabaseProxy.localDatabaseReadyFuture)
        persistFuture.isCompleted ==> false
        fakeLocalDatabase.allModifications ==> Seq(testModification)
        await(fakeLocalDatabase.pendingModifications()) ==> Seq(testModification)
        entityAccess.pendingModifications.modifications ==> Seq(testModification)

        // Once the server acknowledges, pending state clears everywhere without a duplicate POST
        persistGate.success((): Unit)
        await(persistFuture)
        await(fakeLocalDatabase.pendingModifications()) ==> Seq()
        entityAccess.pendingModifications.modifications ==> Seq()
        fakeApiClient.persistCalls.size ==> 1
      }

      "HTTP 200 OK clears pendingModifications even without push socket echo" - async {
        localDatabasePromise.success(fakeLocalDatabase)
        await(remoteDatabaseProxy.localDatabaseReadyFuture)

        await(entityAccess.persistModifications(Seq(testModification)))

        entityAccess.pendingModifications.modifications ==> Seq()
        await(fakeLocalDatabase.pendingModifications()) ==> Seq()
        fakeApiClient.persistCalls.last ==> ((Seq(testModification), true))
      }

      "failed persist keeps modification pending until retry succeeds" - async {
        localDatabasePromise.success(fakeLocalDatabase)
        await(remoteDatabaseProxy.localDatabaseReadyFuture)

        fakeApiClient.setFailPersistWith(Some(new RuntimeException("offline")))
        val failedFuture = entityAccess.persistModifications(Seq(testModification))
        await(failedFuture.failed)

        entityAccess.pendingModifications.modifications ==> Seq(testModification)
        await(fakeLocalDatabase.pendingModifications()) ==> Seq(testModification)

        fakeApiClient.setFailPersistWith(None)
        await(remoteDatabaseProxy.retryPendingModifications())

        entityAccess.pendingModifications.modifications ==> Seq()
        await(fakeLocalDatabase.pendingModifications()) ==> Seq()
      }

      "recovers after failed persist (queryBlockingFutures) and throwing listener" - async {
        // Before localDatabase loads, a failed persist fails queryReflectsModificationsFuture
        fakeApiClient.setFailPersistWith(Some(new RuntimeException("transient failure")))
        await(entityAccess.persistModifications(Seq(testModification)).failed)

        // Subsequent queries must NOT hang or fail because of the failed queryBlockingFuture
        fakeApiClient.setFailPersistWith(None)
        fakeApiClient.addEntities(testUser)
        await(entityAccess.newQuery[User]().data()) ==> Seq(testUser)

        // Throwing listener must not leave isCallingListeners wedged
        var shouldThrow = true
        val listener = new FakeProxyListener()
        entityAccess.registerListener(new JsEntityAccess.Listener {
          override def modificationsAddedOrPendingStateChanged(
              modifications: Seq[EntityModification]
          ): Unit = {
            if (shouldThrow) {
              shouldThrow = false
              throw new RuntimeException("listener boom")
            }
          }
        })
        entityAccess.registerListener(listener)

        await(entityAccess.persistModifications(Seq(testModificationA)).failed)

        // Subsequent persist and listener invocation must succeed
        await(entityAccess.persistModifications(Seq(testModificationB)))
        listener.modifications ==> Seq(Seq(testModificationB))
      }

      "AsyncEntityDerivedStateStore recovers after calculateState() fails" - async {
        val fakeEntityAccess = new hydro.common.testing.FakeJsEntityAccess()
        var shouldFail = true
        var attempts = 0
        val store = new hydro.flux.stores.AsyncEntityDerivedStateStore[Int]()(fakeEntityAccess) {
          override protected def calculateState(): Future[Int] = {
            attempts += 1
            if (shouldFail) {
              shouldFail = false
              Future.failed(new RuntimeException("transient query failure"))
            } else {
              Future.successful(attempts)
            }
          }
          override protected def modificationImpactsState(
              entityModification: EntityModification,
              state: Int,
          ): Boolean = true
        }

        val stateFuture = store.stateFuture
        await(Awaiter.expectEventually.equal(attempts, 1))

        // Trigger another modification; store must retry instead of crashing on stateUpdateInFlight
        fakeEntityAccess.addRemoteModifications(Seq(testModificationA))
        await(stateFuture) ==> 2
      }
    }
  }

  private final class FakeProxyListener extends JsEntityAccess.Listener {
    private val _modifications: mutable.Buffer[Seq[EntityModification]] = mutable.Buffer()

    override def modificationsAddedOrPendingStateChanged(modifications: Seq[EntityModification]) = {
      _modifications += modifications
    }

    def modifications: Seq[Seq[EntityModification]] = _modifications.toVector
  }
}
