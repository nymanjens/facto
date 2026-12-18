package hydro.models.access.webworker

import hydro.common.SerializingTaskQueue
import hydro.models.access.webworker.LocalDatabaseWebWorkerApi.LokiQuery
import hydro.models.access.webworker.LocalDatabaseWebWorkerApi.WriteOperation

import scala.async.Async.async
import scala.async.Async.await
import scala.collection.immutable.Seq
import scala.collection.mutable
import scala.concurrent.Future
import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue
import scala.scalajs.js
import scala.util.Success

private[webworker] final class LocalDatabaseWebWorkerApiMultiDbImpl(
    createCollectionDb: () => LocalDatabaseWebWorkerApi.ForServer = () => new LocalDatabaseWebWorkerApiImpl()
) extends LocalDatabaseWebWorkerApi.ForServer {

  private val collectionNameToDbMap: mutable.Map[String, Future[LocalDatabaseWebWorkerApi.ForServer]] =
    mutable.Map()
  private val serializingWriteQueue: SerializingTaskQueue = SerializingTaskQueue.create()
  private var dbNamePrefix: String = _
  private var inMemory: Boolean = _
  private val changedCollectionsSinceLastSave: mutable.Set[String] = mutable.Set[String]()

  override def createIfNecessary(
      dbName: String,
      inMemory: Boolean,
      separateDbPerCollection: Boolean,
  ): Future[Unit] = {
    require(separateDbPerCollection)

    this.dbNamePrefix = dbName
    this.inMemory = inMemory
    Future.successful((): Unit)
  }

  override def executeDataQuery(lokiQuery: LokiQuery): Future[Seq[js.Dictionary[js.Any]]] = async {
    val db = await(getDbForCollection(lokiQuery.collectionName))
    await(db.executeDataQuery(lokiQuery))
  }

  override def executeCountQuery(lokiQuery: LokiQuery): Future[Int] = async {
    val db = await(getDbForCollection(lokiQuery.collectionName))
    await(db.executeCountQuery(lokiQuery))
  }

  override def applyWriteOperations(operations: Seq[WriteOperation]): Future[Boolean] =
    serializingWriteQueue.schedule {
      combineFuturesInOrder[WriteOperation](
        operations,
        operation =>
          async {
            val db = await(getDbForCollection(operation.collectionName))
            val changed = await(db.applyWriteOperations(Seq(operation)))
            changedCollectionsSinceLastSave.add(operation.collectionName)
            changed
          },
      )
    }

  override def saveDatabase(): Future[Unit] = {
    val collectionsToSave = changedCollectionsSinceLastSave.toVector
    changedCollectionsSinceLastSave.clear()

    Future
      .sequence(collectionsToSave.map { collectionName =>
        async {
          val db = await(getDbForCollection(collectionName))
          await(db.saveDatabase())
        }
      })
      .map(_ => (): Unit)
      .recoverWith { case t: Throwable =>
        changedCollectionsSinceLastSave ++= collectionsToSave
        Future.failed(t)
      }
  }

  override private[webworker] def getWriteOperationsToBroadcast(operations: Seq[WriteOperation]) = {
    for {
      operation <- operations
      dbFuture <- collectionNameToDbMap.get(operation.collectionName).toVector
      db <- dbFuture.value.collect { case Success(resolvedDb) => resolvedDb }.toVector
      operationToBroadcast <- db.getWriteOperationsToBroadcast(Seq(operation))
    } yield operationToBroadcast
  }

  private def combineFuturesInOrder[T](
      iterable: Iterable[T],
      futureFunction: T => Future[Boolean],
  ): Future[Boolean] = {
    var result = Future.successful(false)
    for (elem <- iterable) {
      result = for {
        anythingChangedSoFar <- result
        changed <- futureFunction(elem)
      } yield anythingChangedSoFar || changed
    }
    result
  }

  private def getDbForCollection(collectionName: String): Future[LocalDatabaseWebWorkerApi.ForServer] = {
    collectionNameToDbMap.get(collectionName) match {
      case Some(dbFuture) => dbFuture
      case None =>
        val db = createCollectionDb()
        val dbFuture: Future[LocalDatabaseWebWorkerApi.ForServer] = db
          .createIfNecessary(
            dbName = s"${dbNamePrefix}_$collectionName",
            inMemory = inMemory,
            separateDbPerCollection = false,
          )
          .map(_ => db: LocalDatabaseWebWorkerApi.ForServer)
        collectionNameToDbMap.put(collectionName, dbFuture)
        dbFuture.failed.foreach { _ =>
          if (collectionNameToDbMap.get(collectionName).contains(dbFuture)) {
            collectionNameToDbMap.remove(collectionName)
          }
        }
        dbFuture
    }
  }
}
