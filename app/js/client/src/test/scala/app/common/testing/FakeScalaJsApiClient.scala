package app.common.testing

import app.api.ScalaJsApi.GetAllEntitiesResponse
import app.api.ScalaJsApi.UserPrototype
import app.api.ScalaJsApiClient
import hydro.common.testing.ModificationsBuffer
import hydro.models.modification.EntityModification
import hydro.models.modification.EntityType
import hydro.models.Entity
import hydro.models.access.DbQuery
import hydro.models.access.DbQueryExecutor

import scala.async.Async.async
import scala.async.Async.await
import scala.collection.immutable.Seq
import scala.collection.mutable
import scala.concurrent.Future
import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue
import scala.scalajs.js.typedarray.ArrayBuffer

final class FakeScalaJsApiClient extends ScalaJsApiClient {

  private val modificationsBuffer: ModificationsBuffer = new ModificationsBuffer()
  private val upsertedUserPrototypes: mutable.Buffer[UserPrototype] = mutable.Buffer()
  private val _persistCalls: mutable.Buffer[(Seq[EntityModification], Boolean)] = mutable.Buffer()
  private var failPersistWith: Option[Throwable] = None
  private var persistGate: Option[Future[Unit]] = None

  // **************** Implementation of ScalaJsApiClient trait ****************//
  override def getInitialData() = ???

  override def getAllEntities(types: Seq[EntityType.any]) = Future.successful {
    GetAllEntitiesResponse(
      entitiesMap = {
        for (entityType <- types) yield {
          entityType -> modificationsBuffer.getAllEntitiesOfType(entityType)
        }
      }.toMap,
      nextUpdateToken = modificationsBuffer.nextUpdateToken,
    )
  }

  override def persistEntityModifications(
      modifications: Seq[EntityModification],
      waitUntilQueryReflectsModifications: Boolean,
  ) = {
    _persistCalls += ((modifications, waitUntilQueryReflectsModifications))
    def finish(): Future[Unit] = failPersistWith match {
      case Some(err) => Future.failed(err)
      case None =>
        modificationsBuffer.addModifications(modifications)
        Future.successful((): Unit)
    }
    persistGate match {
      case Some(gate) => gate.flatMap(_ => finish())
      case None       => finish()
    }
  }

  override def executeDataQuery[E <: Entity](dbQuery: DbQuery[E]) =
    queryExecutor(dbQuery.entityType).map(_.data(dbQuery))
  override def executeCountQuery(dbQuery: DbQuery[_ <: Entity]) = {
    def internal[E <: Entity](dbQuery: DbQuery[E]): Future[Int] =
      queryExecutor(dbQuery.entityType).map(_.count(dbQuery))
    internal(dbQuery)
  }
  private def queryExecutor[E <: Entity](implicit
      entityType: EntityType[E]
  ): Future[DbQueryExecutor.Sync[E]] = async {
    val entities = await(getAllEntities(Seq(entityType))).entities(entityType)
    DbQueryExecutor.fromEntities(entities)
  }

  override def upsertUser(userPrototype: UserPrototype): Future[Unit] = async {
    upsertedUserPrototypes += userPrototype
  }

  def storeFileAndReturnHash(bytes: ArrayBuffer): Future[String] = {
    ???
  }

  // **************** Additional methods for tests ****************//
  def addEntities[E <: Entity: EntityType](entities: E*): Unit = {
    modificationsBuffer.addEntities(entities.toVector)
  }

  def allModifications: Seq[EntityModification] = modificationsBuffer.getModifications()

  def allUpsertedUserPrototypes: Seq[UserPrototype] = upsertedUserPrototypes.toVector

  def persistCalls: Seq[(Seq[EntityModification], Boolean)] = _persistCalls.toVector

  def setFailPersistWith(error: Option[Throwable]): Unit = {
    failPersistWith = error
  }

  def setPersistGate(gate: Option[Future[Unit]]): Unit = {
    persistGate = gate
  }
}
