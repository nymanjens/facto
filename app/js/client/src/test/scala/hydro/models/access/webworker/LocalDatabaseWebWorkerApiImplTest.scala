package hydro.models.access.webworker

import app.common.testing.TestObjects._
import app.scala2js.AppConverters._
import hydro.common.testing.Awaiter
import hydro.models.access.LocalDatabaseImpl
import hydro.models.access.LocalDatabaseImpl.SecondaryIndexFunction
import hydro.models.access.PendingModificationsListener
import hydro.models.access.webworker.LocalDatabaseWebWorkerApi.LokiQuery
import hydro.models.access.webworker.LocalDatabaseWebWorkerApi.WriteOperation
import hydro.models.modification.EntityModification
import hydro.scala2js.Scala2Js
import utest._

import scala.async.Async.async
import scala.async.Async.await
import scala.collection.immutable.Seq
import scala.collection.mutable
import scala.concurrent.Future
import scala.concurrent.Promise
import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue
import scala.scalajs.js

object LocalDatabaseWebWorkerApiImplTest extends TestSuite {

  override def tests = TestSuite {
    "areEquivalentEntities" - {
      "empty dictionaries" - {
        LocalDatabaseWebWorkerApiImpl.areEquivalentEntities(js.Dictionary(), js.Dictionary()) ==> true
      }

      "filters special keys" - {
        LocalDatabaseWebWorkerApiImpl.areEquivalentEntities(
          fromLoki = js.Dictionary(
            "meta" -> 5,
            "$loki" -> 6,
            "x" -> 7,
          ),
          fromClient = js.Dictionary(
            "x" -> 7
          ),
        ) ==> true
      }

      "with primitives" - {
        LocalDatabaseWebWorkerApiImpl.areEquivalentEntities(
          fromLoki = js.Dictionary(
            "string" -> "abc",
            "int" -> 6,
            "float" -> 7.3,
          ),
          fromClient = js.Dictionary(
            "string" -> "abc",
            "int" -> 6,
            "float" -> 7.3,
          ),
        ) ==> true
        LocalDatabaseWebWorkerApiImpl.areEquivalentEntities(
          fromLoki = js.Dictionary(
            "string" -> "abc",
            "int" -> 6,
            "float" -> 7.3,
          ),
          fromClient = js.Dictionary(
            "string" -> "abc",
            "int" -> 6,
            "float" -> 7.4,
          ),
        ) ==> false
      }

      "with nested dictionaries" - {
        LocalDatabaseWebWorkerApiImpl.areEquivalentEntities(
          fromLoki = js.Dictionary(
            "nested" -> js.Dictionary(
              "x" -> 7
            )
          ),
          fromClient = js.Dictionary(
            "nested" -> js.Dictionary(
              "x" -> 7
            )
          ),
        ) ==> true
        LocalDatabaseWebWorkerApiImpl.areEquivalentEntities(
          fromLoki = js.Dictionary(
            "nested" -> js.Dictionary(
              "x" -> 7
            )
          ),
          fromClient = js.Dictionary(
            "nested" -> js.Dictionary(
              "x" -> 8
            )
          ),
        ) ==> false
      }

      "with arrays" - {
        LocalDatabaseWebWorkerApiImpl.areEquivalentEntities(
          fromLoki = js.Dictionary(
            "array" -> js.Array(1, 2, "3")
          ),
          fromClient = js.Dictionary(
            "array" -> js.Array(1, 2, "3")
          ),
        ) ==> true
        LocalDatabaseWebWorkerApiImpl.areEquivalentEntities(
          fromLoki = js.Dictionary(
            "array" -> js.Array(1, 2, "3")
          ),
          fromClient = js.Dictionary(
            "array" -> js.Array(1, 2, 3)
          ),
        ) ==> false
      }
    }

    "SaveCoalescer" - {
      "coalesces concurrent saves into active + single follow-up save" - async {
        val savePromises = mutable.Buffer[Promise[Unit]]()
        val coalescer = new LocalDatabaseWebWorkerApiImpl.SaveCoalescer(() => {
          val p = Promise[Unit]()
          savePromises += p
          p.future
        })

        val f1 = coalescer.save()
        val f2 = coalescer.save()
        val f3 = coalescer.save()

        // Only 1 underlying save should have started while active
        savePromises.size ==> 1
        f1.isCompleted ==> false
        f2.isCompleted ==> false
        f3.isCompleted ==> false

        // Completing save #1 resolves f1 and kicks off exactly 1 follow-up save for f2 & f3
        savePromises(0).success((): Unit)
        await(f1)
        savePromises.size ==> 2
        f2.isCompleted ==> false
        f3.isCompleted ==> false

        // Completing save #2 resolves both f2 and f3 with no extra save started
        savePromises(1).success((): Unit)
        await(Future.sequence(Seq(f2, f3)))
        savePromises.size ==> 2
      }
    }

    "LocalDatabaseWebWorkerApiMultiDbImpl" - {
      "caches Future[ForServer] without double-loading and preserves dirty collections written during save" - async {
        var createdCount = 0
        val createdDbs = mutable.Buffer[FakeCollectionDb]()
        val multiDb = new LocalDatabaseWebWorkerApiMultiDbImpl(createCollectionDb = () => {
          createdCount += 1
          val db = new FakeCollectionDb()
          createdDbs += db
          db
        })
        await(
          multiDb.createIfNecessary(
            dbName = "test-multi-db",
            inMemory = true,
            separateDbPerCollection = true,
          )
        )

        // Fire two concurrent queries for the same collection before createIfNecessary resolves
        val q1 = multiDb.executeCountQuery(LokiQuery(collectionName = "tasks"))
        val q2 = multiDb.executeCountQuery(LokiQuery(collectionName = "tasks"))
        await(Awaiter.expectEventually.equal(createdCount, 1))

        val tasksDb = createdDbs.head
        tasksDb.createPromise.success((): Unit)
        await(Future.sequence(Seq(q1, q2))) ==> Seq(0, 0)
        createdCount ==> 1

        // Write once, start saveDatabase() (paused), write again during save
        await(
          multiDb
            .applyWriteOperations(
              Seq(WriteOperation.Insert("tasks", js.Dictionary[js.Any]("id" -> "1")))
            )
            .map(_ => (): Unit)
        )
        val save1 = multiDb.saveDatabase()
        await(Awaiter.expectEventually.equal(tasksDb.savePromises.size, 1))

        // Concurrent write while save1 is in flight marks "tasks" dirty again
        await(
          multiDb
            .applyWriteOperations(
              Seq(WriteOperation.Insert("tasks", js.Dictionary[js.Any]("id" -> "2")))
            )
            .map(_ => (): Unit)
        )
        tasksDb.savePromises.head.success((): Unit)
        await(save1)

        // A second saveDatabase() MUST still save "tasks" because of the write during save1
        val save2 = multiDb.saveDatabase()
        await(Awaiter.expectEventually.equal(tasksDb.savePromises.size, 2))
        tasksDb.savePromises(1).success((): Unit)
        await(save2)
      }
    }

    "LocalDatabaseImpl" - {
      "batches Update lookups per entityType and registers pendingModifications broadcast collection" - async {
        val fakeClient = new FakeWebWorkerClient()
        implicit val webWorker: LocalDatabaseWebWorkerApi.ForClient = fakeClient
        implicit val secondaryIndexFunction: SecondaryIndexFunction = SecondaryIndexFunction(_ => Seq())

        val db = await(LocalDatabaseImpl.createInMemoryForTests())
        db.registerPendingModificationsListener(new PendingModificationsListener {
          override def onPendingModificationAddedByOtherInstance(modification: EntityModification): Unit = {}
          override def onPendingModificationRemovedByOtherInstance(
              modificationPseudoUniqueIdentifier: Long
          ): Unit = {}
        })

        // Trigger a batched applyModifications with 2 updates of the same entityType
        val userA = testUserA.copy(idOption = Some(101L))
        val userB = testUserB.copy(idOption = Some(102L))
        fakeClient.seedQueryResult(Seq(Scala2Js.toJsMap(userA), Scala2Js.toJsMap(userB)))

        await(
          db.applyModifications(
            Seq(
              EntityModification.Update(userA.copy(name = "A2")),
              EntityModification.Update(userB.copy(name = "B2")),
            )
          ).map(_ => (): Unit)
        )

        // Both User updates should have been fetched in a SINGLE batched AnyOf query
        fakeClient.executedDataQueries.size ==> 1
        // registerPendingModificationsListener should have issued AddCollection(broadcastWriteOperations = true)
        fakeClient.appliedWriteBatches.flatten.exists {
          case WriteOperation.AddCollection("pendingModifications", _, _, true) => true
          case _                                                                => false
        } ==> true
      }
    }
  }

  private final class FakeCollectionDb extends LocalDatabaseWebWorkerApi.ForServer {
    val createPromise: Promise[Unit] = Promise()
    val savePromises: mutable.Buffer[Promise[Unit]] = mutable.Buffer()

    override def createIfNecessary(
        dbName: String,
        inMemory: Boolean,
        separateDbPerCollection: Boolean,
    ): Future[Unit] = createPromise.future

    override def executeDataQuery(lokiQuery: LokiQuery): Future[Seq[js.Dictionary[js.Any]]] =
      Future.successful(Seq())

    override def executeCountQuery(lokiQuery: LokiQuery): Future[Int] =
      Future.successful(0)

    override def applyWriteOperations(operations: Seq[WriteOperation]): Future[Boolean] =
      Future.successful(true)

    override def saveDatabase(): Future[Unit] = {
      val p = Promise[Unit]()
      savePromises += p
      p.future
    }

    override private[webworker] def getWriteOperationsToBroadcast(
        operations: Seq[WriteOperation]
    ): Seq[WriteOperation] = Seq()
  }

  private final class FakeWebWorkerClient extends LocalDatabaseWebWorkerApi.ForClient {
    val executedDataQueries: mutable.Buffer[LokiQuery] = mutable.Buffer()
    val appliedWriteBatches: mutable.Buffer[Seq[WriteOperation]] = mutable.Buffer()
    private var nextQueryResult: Seq[js.Dictionary[js.Any]] = Seq()

    def seedQueryResult(result: Seq[js.Dictionary[js.Any]]): Unit = {
      nextQueryResult = result
    }

    override def createIfNecessary(
        dbName: String,
        inMemory: Boolean,
        separateDbPerCollection: Boolean,
    ): Future[Unit] = Future.successful((): Unit)

    override def executeDataQuery(lokiQuery: LokiQuery): Future[Seq[js.Dictionary[js.Any]]] = {
      executedDataQueries += lokiQuery
      Future.successful(nextQueryResult)
    }

    override def executeCountQuery(lokiQuery: LokiQuery): Future[Int] =
      Future.successful(nextQueryResult.size)

    override def applyWriteOperations(operations: Seq[WriteOperation]): Future[Boolean] = {
      appliedWriteBatches += operations
      Future.successful(true)
    }

    override def saveDatabase(): Future[Unit] = Future.successful((): Unit)

    override def registerListener(listener: LocalDatabaseWebWorkerApi.ForClient.Listener): Unit = {}
  }
}
