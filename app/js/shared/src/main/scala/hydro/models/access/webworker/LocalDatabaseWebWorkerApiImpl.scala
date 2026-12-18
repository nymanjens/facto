package hydro.models.access.webworker

import hydro.common.Annotations.visibleForTesting

import scala.scalajs.js.JSConverters._
import scala.async.Async.async
import scala.async.Async.await
import hydro.jsfacades.LokiJs
import hydro.jsfacades.LokiJs.FilterFactory.Operation
import hydro.models.access.webworker.LocalDatabaseWebWorkerApi.LokiQuery
import hydro.models.access.webworker.LocalDatabaseWebWorkerApi.WriteOperation
import hydro.models.access.webworker.LocalDatabaseWebWorkerApi.WriteOperation._
import hydro.models.access.webworker.LocalDatabaseWebWorkerApiImpl.areEquivalentEntities
import org.scalajs.dom.console

import scala.collection.immutable.Seq
import scala.collection.mutable
import scala.concurrent.Future
import scala.concurrent.Promise
import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue
import scala.scalajs.js

private[webworker] final class LocalDatabaseWebWorkerApiImpl extends LocalDatabaseWebWorkerApi.ForServer {
  private val nameToLokiDbs: mutable.Map[String, Future[LokiJs.Database]] = mutable.Map()
  private var currentLokiDb: LokiJs.Database = _
  private val collectionsToBroadcast: mutable.Set[String] = mutable.Set()
  private val saveCoalescer = new LocalDatabaseWebWorkerApiImpl.SaveCoalescer(() =>
    currentLokiDb.saveDatabase()
  )

  override def createIfNecessary(
      dbName: String,
      inMemory: Boolean,
      separateDbPerCollection: Boolean,
  ): Future[Unit] = {
    require(!separateDbPerCollection)

    if (!nameToLokiDbs.contains(dbName)) {
      val newLokiDb =
        if (inMemory) {
          LokiJs.Database.inMemoryForTests(dbName)
        } else {
          LokiJs.Database.persistent(dbName)
        }

      nameToLokiDbs.put(
        dbName,
        async {
          await(newLokiDb.loadDatabase())
          newLokiDb
        },
      )
    }

    nameToLokiDbs(dbName).map { db =>
      if (currentLokiDb != db) {
        collectionsToBroadcast.clear()
      }
      currentLokiDb = db
      (): Unit
    }
  }

  override def executeDataQuery(lokiQuery: LokiQuery): Future[Seq[js.Dictionary[js.Any]]] =
    Future.successful(toResultSet(lokiQuery) match {
      case Some(r) => r.data().toVector
      case None    => Seq()
    })

  override def executeCountQuery(lokiQuery: LokiQuery): Future[Int] =
    Future.successful(toResultSet(lokiQuery) match {
      case Some(r) => r.count()
      case None    => 0
    })

  private def toResultSet(lokiQuery: LokiQuery): Option[LokiJs.ResultSet] = {
    currentLokiDb.getCollection(lokiQuery.collectionName) match {
      case None =>
        console.log(
          s"  Warning: Tried to query ${lokiQuery.collectionName}, but that collection doesn't exist"
        )
        None

      case Some(lokiCollection) =>
        var resultSet = lokiCollection.chain()
        for (filter <- lokiQuery.filter) {
          resultSet = resultSet.find(filter)
        }
        for (sorting <- lokiQuery.sorting) {
          resultSet = resultSet.compoundsort(sorting)
        }
        for (limit <- lokiQuery.limit) {
          resultSet = resultSet.limit(limit)
        }
        Some(resultSet)
    }
  }

  override def applyWriteOperations(operations: Seq[WriteOperation]): Future[Boolean] = {
    val changedSeq: Seq[Boolean] =
      for (operation <- operations)
        yield operation match {
          case Insert(collectionName, obj) =>
            val lokiCollection = getCollection(collectionName)
            findById(lokiCollection, obj("id")) match {
              case Some(entity) => false
              case None =>
                lokiCollection.insert(obj)
                true
            }

          case Update(collectionName, updatedObj, abortUnlessExistingValueEquals) =>
            val lokiCollection = getCollection(collectionName)
            findById(lokiCollection, updatedObj("id")) match {
              case None => false
              case Some(e) if areEquivalentEntities(fromLoki = e, fromClient = updatedObj) =>
                false
              case Some(e)
                  if abortUnlessExistingValueEquals.isDefined &&
                    !areEquivalentEntities(fromLoki = e, fromClient = abortUnlessExistingValueEquals.get) =>
                // Abort
                false
              case Some(e) =>
                lokiCollection.findAndRemove(
                  LokiJs.FilterFactory.keyValueFilter(Operation.Equal, "id", updatedObj("id"))
                )
                lokiCollection.insert(updatedObj)
                true
            }

          case Remove(collectionName, id) =>
            val lokiCollection = getCollection(collectionName)
            findById(lokiCollection, id) match {
              case None => false
              case Some(entity) =>
                lokiCollection.findAndRemove(LokiJs.FilterFactory.keyValueFilter(Operation.Equal, "id", id))
                true
            }

          case AddCollection(collectionName, uniqueIndices, indices, broadcastWriteOperations) =>
            if (broadcastWriteOperations) {
              collectionsToBroadcast.add(collectionName)
            }
            if (currentLokiDb.getCollection(collectionName).isEmpty) {
              currentLokiDb.addCollection(
                collectionName,
                uniqueIndices = uniqueIndices,
                indices = indices,
              )
              true
            } else {
              false
            }

          case RemoveCollection(collectionName) =>
            currentLokiDb.removeCollection(collectionName)
            collectionsToBroadcast.remove(collectionName)
            true
        }

    Future.successful(changedSeq contains true)
  }

  override def saveDatabase(): Future[Unit] = {
    saveCoalescer.save()
  }

  override private[webworker] def getWriteOperationsToBroadcast(operations: Seq[WriteOperation]) = {
    operations.filter(operation => collectionsToBroadcast contains operation.collectionName)
  }

  private def findById(lokiCollection: LokiJs.Collection, id: js.Any): Option[js.Dictionary[js.Any]] = {
    lokiCollection
      .chain()
      .find(LokiJs.FilterFactory.keyValueFilter(Operation.Equal, "id", id))
      .limit(1)
      .data()
      .toVector match {
      case Seq(e) => Some(e)
      case Seq()  => None
    }
  }

  private def getCollection(collectionName: String): LokiJs.Collection = {
    currentLokiDb
      .getCollection(collectionName)
      .getOrElse(throw new IllegalArgumentException(s"Could not get collection $collectionName"))
  }
}
object LocalDatabaseWebWorkerApiImpl {

  /**
   * Coalesces concurrent save requests so at most one save is in flight and at most one follow-up save is
   * queued. Every caller's returned Future resolves only after a save that began *after* the call completes.
   */
  private[webworker] final class SaveCoalescer(performSave: () => Future[Unit]) {
    private var activeSaveFuture: Option[Future[Unit]] = None
    private var queuedSavePromise: Option[Promise[Unit]] = None

    def save(): Future[Unit] = {
      activeSaveFuture match {
        case None =>
          val promise = Promise[Unit]()
          val future = promise.future
          activeSaveFuture = Some(future)
          runSave(promise)
          future

        case Some(_) =>
          queuedSavePromise match {
            case Some(existingQueued) => existingQueued.future
            case None =>
              val nextPromise = Promise[Unit]()
              queuedSavePromise = Some(nextPromise)
              nextPromise.future
          }
      }
    }

    private def runSave(promise: Promise[Unit]): Unit = {
      performSave().onComplete { result =>
        queuedSavePromise match {
          case Some(nextPromise) =>
            queuedSavePromise = None
            activeSaveFuture = Some(nextPromise.future)
            runSave(nextPromise)
          case None =>
            activeSaveFuture = None
        }
        promise.complete(result)
      }
    }
  }

  @visibleForTesting
  private[webworker] def areEquivalentEntities(
      fromLoki: js.Dictionary[js.Any],
      fromClient: js.Dictionary[js.Any],
  ): Boolean = {
    areEquivalent(fromLoki.filterKeys(k => k != "meta" && k != "$loki").toJSDictionary, fromClient)
  }

  private def areEquivalent(a: Any, b: Any): Boolean = {
    def areEquivalentDictionaries(a: js.Dictionary[_], b: js.Dictionary[_]): Boolean = {
      (a.keys == b.keys) && a.keys.forall { key =>
        areEquivalent(a(key), b(key))
      }
    }
    def areEquivalentArrays(a: js.Array[_], b: js.Array[_]): Boolean = {
      (a.length == b.length) && (a zip b).forall { case (elemA, elemB) =>
        areEquivalent(elemA, elemB)
      }
    }

    (a, b) match {
      case (valueA: js.Array[_], valueB: js.Array[_]) => areEquivalentArrays(valueA, valueB)
      case (valueA: js.Object, valueB: js.Object) =>
        areEquivalentDictionaries(
          valueA.asInstanceOf[js.Dictionary[_]],
          valueB.asInstanceOf[js.Dictionary[_]],
        )
      case (valueA, valueB) => valueA == valueB
    }
  }
}
