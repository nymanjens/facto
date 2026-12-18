package hydro.models.slick

import hydro.models.slick.SlickUtils.dbApi._
import hydro.models.slick.SlickUtils.dbRun
import hydro.models.Entity

import scala.collection.immutable.Seq

final class SlickEntityManager[E <: Entity] private (implicit val tableDef: SlickEntityTableDef[E]) {

  // ********** Management methods ********** //
  def createTable(): Unit = {
    //Logger.info(
    //  s"Creating table `${tableDef.tableName}`:\n        " +
    //    newQuery.schema.createStatements.mkString("\n"))
    dbRun(newQuery.schema.create)
  }

  // ********** Mutators ********** //
  def addNewAction(entityWithId: E): DBIO[Unit] = {
    require(entityWithId.idOption.isDefined, s"This entity has no id ($entityWithId)")
    newQuery
      .forceInsert(entityWithId)
      .map { affectedRows =>
        require(affectedRows == 1, s"Query affected $affectedRows rows")
      }(scala.concurrent.ExecutionContext.global)
  }

  def updateIfExistsAction(entityWithId: E): DBIO[Int] = {
    require(entityWithId.idOption.isDefined, s"This entity has no id ($entityWithId)")
    newQuery.filter(_.id === entityWithId.id).update(entityWithId)
  }

  def removeIfExistsAction(entityId: Long): DBIO[Int] = {
    newQuery.filter(_.id === entityId).delete
  }

  def addNew(entityWithId: E): Unit = {
    dbRun(addNewAction(entityWithId))
  }

  def updateIfExists(entityWithId: E): Unit = {
    dbRun(updateIfExistsAction(entityWithId))
  }

  def removeIfExists(entityId: Long): Unit = {
    dbRun(removeIfExistsAction(entityId))
  }

  // ********** Getters ********** //
  def fetchAll(): Seq[E] = dbRun(newQuery).toVector

  def newQuery: TableQuery[tableDef.Table] = new TableQuery(tableDef.table)
}
object SlickEntityManager {
  def forType[E <: Entity: SlickEntityTableDef]: SlickEntityManager[E] = new SlickEntityManager[E]
}
