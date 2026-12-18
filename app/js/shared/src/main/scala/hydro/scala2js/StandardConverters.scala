package hydro.scala2js

import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import hydro.common.GuavaReplacement.ImmutableBiMap
import hydro.common.OrderToken
import app.models.access.ModelFields
import app.models.modification.EntityTypes
import app.scala2js.AppConverters
import app.scala2js.AppConverters.fromEntityType
import hydro.common.time.LocalDateTime
import hydro.common.CollectionUtils
import hydro.common.GuavaReplacement
import hydro.models.Entity
import hydro.models.access.ModelField
import hydro.models.modification.EntityModification
import hydro.models.modification.EntityType
import hydro.models.UpdatableEntity
import hydro.models.UpdatableEntity.LastUpdateTime
import hydro.scala2js.Scala2Js.Converter
import hydro.scala2js.Scala2Js.MapConverter

import scala.collection.immutable.Seq
import scala.concurrent.duration.FiniteDuration
import scala.concurrent.duration._
import scala.scalajs.js
import scala.scalajs.js.JSConverters._

object StandardConverters {

  // **************** Convertor generators **************** //
  def fromModelField[V](modelField: ModelField[V, _]): Converter[V] = {
    def fromFieldType[V1](fieldType: ModelField.FieldType[V1]): Converter[V1] = {
      val result = fieldType match {
        case ModelField.FieldType.OptionType(valueFieldType) => optionConverter(fromFieldType(valueFieldType))
        case ModelField.FieldType.BooleanType                => BooleanConverter
        case ModelField.FieldType.IntType                    => IntConverter
        case ModelField.FieldType.LongType                   => LongConverter
        case ModelField.FieldType.DoubleType                 => DoubleConverter
        case ModelField.FieldType.StringType                 => StringConverter
        case ModelField.FieldType.LocalDateTimeType          => LocalDateTimeConverter
        case ModelField.FieldType.FiniteDurationType         => FiniteDurationConverter
        case ModelField.FieldType.StringSeqType              => seqConverter(StringConverter)
        case ModelField.FieldType.OrderTokenType             => OrderTokenConverter
      }
      result.asInstanceOf[Converter[V1]]
    }
    fromFieldType(modelField.fieldType)
  }

  def enumConverter[T](stableNameMapper: T => String, values: Seq[T]): Converter[T] = {
    val valueToNumber: ImmutableBiMap[T, Int] =
      CollectionUtils.toBiMapWithStableIntKeys(stableNameMapper = stableNameMapper, values = values)

    new Converter[T] {
      override def toJs(value: T) = Scala2Js.toJs(valueToNumber.get(value))
      override def toScala(value: js.Any) = valueToNumber.inverse().get(Scala2Js.toScala[Int](value))
    }
  }

  implicit def seqConverter[A: Converter]: Converter[Seq[A]] =
    new Converter[Seq[A]] {
      override def toJs(seq: Seq[A]) =
        seq.toStream.map(Scala2Js.toJs[A]).toJSArray
      override def toScala(value: js.Any) =
        value.asInstanceOf[js.Array[js.Any]].toStream.map(Scala2Js.toScala[A]).toVector
    }

  implicit def optionConverter[V: Converter]: Converter[Option[V]] =
    new Converter[Option[V]] {
      override def toJs(option: Option[V]) = option match {
        case Some(v) => Scala2Js.toJs(v)
        case None    => null
      }
      override def toScala(value: js.Any) = {
        if (value == null) {
          None
        } else {
          Some(Scala2Js.toScala[V](value))
        }
      }
    }

  // **************** General converters **************** //
  implicit object NullConverter extends Converter[js.Any] {
    override def toJs(obj: js.Any) = obj
    override def toScala(obj: js.Any) = obj
  }

  implicit object StringConverter extends Converter[String] {
    override def toJs(string: String) = string
    override def toScala(value: js.Any) = value.asInstanceOf[String]
  }

  implicit object BooleanConverter extends Converter[Boolean] {
    override def toJs(bool: Boolean) = bool
    override def toScala(value: js.Any) = value.asInstanceOf[Boolean]
  }

  implicit object IntConverter extends Converter[Int] {
    override def toJs(int: Int) = int
    override def toScala(value: js.Any) = value.asInstanceOf[Int]
  }

  implicit object LongConverter extends Converter[Long] {
    private final val twoPower63: Long = 1L << 63
    // Converts 6 bits into a single character.
    private final val charLookupTable: GuavaReplacement.ImmutableBiMap[Int, Char] = {
      // Sorted via Javascript default sort.
      val lookupTableString = "+/0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
      val resultBuilder = GuavaReplacement.ImmutableBiMap.builder[Int, Char]()
      for ((char, index) <- lookupTableString.zipWithIndex) {
        resultBuilder.put(index, char)
      }
      resultBuilder.build()
    }
    private final val bitsLookupTable: GuavaReplacement.ImmutableBiMap[Char, Int] = charLookupTable.inverse()

    override def toJs(long: Long) = {
      // Note: Negative numbers are moved into the positive part of the long range so alphabetical
      // ordering is the same as numerical order
      var number = if (long < 0) long + twoPower63 else long

      require(number >= 0)

      val stringBuilder = StringBuilder.newBuilder
      for (_ <- 0 until 10) {
        stringBuilder.append(charLookupTable.get(number.toInt & 0x3f))
        number = number >> 6
      }
      require(number.toInt >> 3 == 0)
      stringBuilder.append(charLookupTable.get {
        if (long < 0) number.toInt
        else 0x20 + number.toInt
      })
      val result = stringBuilder.reverse.toString()
      require(result.length == 11)
      result
    }
    override def toScala(value: js.Any) = {
      val string = value.asInstanceOf[String]
      require(string.length == 11)

      val firstBits = bitsLookupTable.get(string(0))
      var result: Long = firstBits & 0x7
      for (char <- string.substring(1)) {
        result = result << 6
        result += bitsLookupTable.get(char)
      }

      if ((firstBits & 0x20) == 0) {
        result -= twoPower63
      }
      result
    }
  }

  implicit object DoubleConverter extends Converter[Double] {
    override def toJs(double: Double) = double
    override def toScala(value: js.Any) = value.asInstanceOf[Double]
  }

  implicit object LocalDateTimeConverter extends Converter[LocalDateTime] {

    private val secondsInDay: Long = 60L * 60L * 24L

    override def toJs(dateTime: LocalDateTime) = {
      val epochDay = dateTime.toLocalDate.toEpochDay
      val secondOfDay = dateTime.toLocalTime.toSecondOfDay.toLong
      val combinedLong = epochDay * secondsInDay + secondOfDay
      Scala2Js.toJs(combinedLong)(LongConverter)
    }
    override def toScala(value: js.Any) = {
      val combinedLong = Scala2Js.toScala[Long](value)(LongConverter)
      val rawDiv = combinedLong / secondsInDay
      val rawMod = combinedLong % secondsInDay
      val (epochDay, secondOfDay) =
        if (rawMod < 0) (rawDiv - 1, rawMod + secondsInDay)
        else (rawDiv, rawMod)
      LocalDateTime.of(LocalDate.ofEpochDay(epochDay), LocalTime.ofSecondOfDay(secondOfDay))
    }
  }

  implicit object InstantConverter extends Converter[Instant] {
    override def toJs(value: Instant) = {
      js.Array[js.Any](Scala2Js.toJs(value.getEpochSecond), value.getNano)
    }
    override def toScala(value: js.Any) = value.asInstanceOf[js.Array[js.Any]].toVector match {
      case Seq(epochSecond, nano) =>
        Instant.ofEpochSecond(Scala2Js.toScala[Long](epochSecond), Scala2Js.toScala[Int](nano))
    }
  }

  implicit object FiniteDurationConverter extends Converter[FiniteDuration] {

    private val secondsInDay = 60 * 60 * 24

    override def toJs(duration: FiniteDuration) = {
      Scala2Js.toJs(duration.toMillis)
    }
    override def toScala(value: js.Any) = {
      Scala2Js.toScala[Long](value).millis
    }
  }

  implicit object OrderTokenConverter extends Converter[OrderToken] {
    override def toJs(token: OrderToken) = {
      token.parts.toJSArray
    }
    override def toScala(value: js.Any) = {
      OrderToken(value.asInstanceOf[js.Array[Int]].toList)
    }
  }

  implicit object LastUpdateTimeConverter extends Converter[LastUpdateTime] {
    override def toJs(value: LastUpdateTime) = {
      val timePerFieldJs = value.timePerField.map { case (field, time) =>
        js.Array[js.Any](ModelFields.toNumber(field), Scala2Js.toJs(time))
      }.toJSArray
      js.Array[js.Any](timePerFieldJs, Scala2Js.toJs(value.otherFieldsTime))
    }
    override def toScala(value: js.Any) = {
      val array = value.asInstanceOf[js.Array[js.Any]]
      val timePerFieldJs = array(0).asInstanceOf[js.Array[js.Any]]
      val timePerField = timePerFieldJs.toVector
        .map { item =>
          val arr = item.asInstanceOf[js.Array[js.Any]]
          ModelFields.fromNumber(Scala2Js.toScala[Int](arr(0))) -> Scala2Js.toScala[Instant](arr(1))
        }
        .toMap[ModelField.any, Instant]
      val otherFieldsTime = Scala2Js.toScala[Option[Instant]](array(1))
      LastUpdateTime(timePerField, otherFieldsTime)
    }
  }

  implicit val EntityTypeConverter: Converter[EntityType.any] =
    enumConverter(stableNameMapper = _.name, values = EntityTypes.all)

  implicit object EntityModificationConverter extends Converter[EntityModification] {
    private val addNumber: Int = 1
    private val updateNumber: Int = 2
    private val removeNumber: Int = 3

    override def toJs(modification: EntityModification) = {
      def internal[E <: Entity] = {
        val result = js.Array[js.Any]()

        result.push(Scala2Js.toJs[EntityType.any](modification.entityType))
        modification match {
          case EntityModification.Add(entity) =>
            result.push(addNumber)
            result.push(
              Scala2Js.toJs(entity.asInstanceOf[E])(
                AppConverters.fromEntityType(modification.entityType.asInstanceOf[EntityType[E]])
              )
            )
          case EntityModification.Update(entity) =>
            result.push(updateNumber)
            result.push(
              Scala2Js.toJs(entity.asInstanceOf[E])(
                AppConverters.fromEntityType(modification.entityType.asInstanceOf[EntityType[E]])
              )
            )
          case EntityModification.Remove(entityId) =>
            result.push(removeNumber)
            result.push(Scala2Js.toJs(entityId))
        }

        result
      }
      internal
    }

    override def toScala(value: js.Any) = {
      def internal[E <: Entity] = {
        val array = value.asInstanceOf[js.Array[js.Any]]
        implicit val entityType = Scala2Js.toScala[EntityType.any](array(0)).asInstanceOf[EntityType[E]]
        val modificationTypeNumber = Scala2Js.toScala[Int](array(1))

        array.toVector match {
          case Vector(_, _, entity) if modificationTypeNumber == addNumber =>
            EntityModification.Add(Scala2Js.toScala[E](entity))
          case Vector(_, _, entity) if modificationTypeNumber == updateNumber =>
            def updateInternal[E2 <: UpdatableEntity] = {
              implicit val castEntityType = entityType.asInstanceOf[EntityType[E2]]
              EntityModification.Update(Scala2Js.toScala[E2](entity))
            }
            updateInternal
          case Vector(_, _, entityId) if modificationTypeNumber == removeNumber =>
            EntityModification.Remove(Scala2Js.toScala[Long](entityId))(entityType)
        }
      }
      internal
    }
  }

  // **************** Entity converters **************** //
  final class EntityConverter[E <: Entity: EntityType](
      allFieldsWithoutId: Seq[ModelField[_, E]] = Seq(),
      toScalaWithoutId: EntityConverter.DictWrapper[E] => E,
  ) extends MapConverter[E] {
    override def toJs(entity: E) = {
      val result = js.Dictionary[js.Any]()

      def addField[V](field: ModelField[V, E]): Unit = {
        result.update(field.name, Scala2Js.toJs(field.get(entity), field))
      }
      for (field <- allFieldsWithoutId) {
        addField(field)
      }
      for (id <- entity.idOption) {
        result.update(ModelFields.id[E].name, Scala2Js.toJs(id, ModelFields.id[E]))
      }
      entity match {
        case updatableEntity: UpdatableEntity =>
          result.update("lastUpdateTime", Scala2Js.toJs(updatableEntity.lastUpdateTime))
        case _ =>
      }
      result
    }

    override def toScala(dict: js.Dictionary[js.Any]) = {
      var entity = toScalaWithoutId(new EntityConverter.DictWrapper(dict))

      val idOption = dict.get(ModelFields.id[E].name).map(Scala2Js.toScala[Long])
      if (idOption.isDefined) {
        entity = Entity.withId(idOption.get, entity)
      }

      entity match {
        case updatableEntity: UpdatableEntity =>
          val lastUpdateTime = Scala2Js.toScala[LastUpdateTime](dict("lastUpdateTime"))
          entity = updatableEntity.withLastUpdateTime(lastUpdateTime).asInstanceOf[E]
        case _ =>
      }

      entity
    }
  }
  object EntityConverter {
    final class DictWrapper[E <: Entity: EntityType](val dict: js.Dictionary[js.Any]) {
      def getRequired[V](field: ModelField[V, E]): V = {
        require(dict.contains(field.name), s"Key ${field.name} is missing from ${js.JSON.stringify(dict)}")
        Scala2Js.toScala[V](dict(field.name))(fromModelField(field))
      }
    }
  }
}
