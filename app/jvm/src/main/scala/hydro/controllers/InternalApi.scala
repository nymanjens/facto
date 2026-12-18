package hydro.controllers

import java.nio.ByteBuffer

import akka.stream.scaladsl._
import app.api.ScalaJsApi.HydroPushSocketPacket
import app.api.ScalaJsApi.HydroPushSocketPacket.EntityModificationsWithToken
import app.api.ScalaJsApi.UpdateToken
import app.api.ScalaJsApiServerFactory
import app.models.access.JvmEntityAccess
import app.models.user.User
import boopickle.Default._
import app.api.Picklers._
import app.AppVersion
import com.google.inject.Inject
import hydro.api.EntityPermissions
import hydro.api.ScalaJsApiRequest
import hydro.common.UpdateTokens.toInstant
import hydro.common.UpdateTokens.toUpdateToken
import hydro.common.publisher.Publishers
import hydro.common.time.Clock
import hydro.controllers.InternalApi.ScalaJsApiCaller
import hydro.controllers.helpers.AuthenticatedAction
import hydro.models.modification.EntityModificationEntity
import hydro.models.slick.SlickUtils.dbApi._
import hydro.models.slick.SlickUtils.dbRun
import hydro.models.slick.SlickUtils.instantToSqlTimestampMapper
import hydro.models.slick.StandardSlickEntityTableDefs.EntityModificationEntityDef
import play.api.i18n.I18nSupport
import play.api.i18n.MessagesApi
import play.api.mvc._

import scala.collection.immutable.Seq
import scala.concurrent.Future
import scala.concurrent.duration._

final class InternalApi @Inject() (implicit
    override val messagesApi: MessagesApi,
    components: ControllerComponents,
    clock: Clock,
    entityAccess: JvmEntityAccess,
    entityPermissions: EntityPermissions,
    scalaJsApiServerFactory: ScalaJsApiServerFactory,
    playConfiguration: play.api.Configuration,
    env: play.api.Environment,
    scalaJsApiCaller: ScalaJsApiCaller,
) extends AbstractController(components)
    with I18nSupport {

  def scalaJsApiPost(path: String) = AuthenticatedAction.forApiAsync(parse.raw) {
    implicit user => implicit request =>
      implicit val ec = components.executionContext
      Future {
        scala.concurrent.blocking {
          val requestBuffer: ByteBuffer = request.body.asBytes(parse.UNLIMITED).get.asByteBuffer
          val argsMap = Unpickle[Map[String, ByteBuffer]].fromBytes(requestBuffer)

          val bytes = doScalaJsApiCall(path, argsMap)
          Ok(bytes)
        }
      }
  }

  def scalaJsApiGet(path: String) = AuthenticatedAction.forApiAsync(parse.raw) {
    implicit user => implicit request =>
      implicit val ec = components.executionContext
      Future {
        scala.concurrent.blocking {
          val bytes = doScalaJsApiCall(path, argsMap = Map())
          Ok(bytes)
        }
      }
  }

  def scalaJsApiWebsocket = WebSocket.acceptOrResult[Array[Byte], Array[Byte]] { request =>
    Future.successful {
      AuthenticatedAction.getAuthenticatedUser(request) match {
        case None =>
          Left(Results.Unauthorized)
        case Some(user) =>
          implicit val implicitUser: User = user
          Right(
            Flow[Array[Byte]].map { requestBytes =>
              val apiRequest = Unpickle[ScalaJsApiRequest].fromBytes(ByteBuffer.wrap(requestBytes))

              doScalaJsApiCall(apiRequest.path, apiRequest.args)
            }
          )
      }
    }
  }

  def hydroPushSocketWebsocket(updateToken: UpdateToken) =
    WebSocket.acceptOrResult[Array[Byte], Array[Byte]] { request =>
      Future.successful {
        AuthenticatedAction.getAuthenticatedUser(request) match {
          case None =>
            Left(Results.Unauthorized)
          case Some(user) =>
            implicit val implicitUser: User = user
            Right(buildHydroPushSocketFlow(updateToken))
        }
      }
    }

  private[controllers] def buildHydroPushSocketFlow(
      updateToken: UpdateToken,
      heartbeatInterval: FiniteDuration = 5.seconds,
  )(implicit user: User): Flow[Array[Byte], Array[Byte], _] = {
    def packetToBytes(packet: HydroPushSocketPacket): Array[Byte] = {
      val responseBuffer = Pickle.intoBytes(packet)
      val data: Array[Byte] = Array.ofDim[Byte](responseBuffer.remaining())
      responseBuffer.get(data)
      data
    }

    val liveAndInitialSource: Source[Array[Byte], _] =
      Publishers.toBoundedSourceWithInitialSnapshot[EntityModificationsWithToken, Array[Byte]](
        publisher = entityAccess.entityModificationPublisher,
        initialElements = () => {
          // All modifications are idempotent so we can use the time when we started getting the entities as next
          // update token.
          val nextUpdateToken: UpdateToken = toUpdateToken(clock.nowInstant)

          val modifications = {
            // Subtract a 2-second safety margin to compensate for MySQL's 1-second timestamp precision on the
            // `date` column so modifications written in the same second as `updateToken` cannot be skipped.
            val sinceInstant = toInstant(updateToken).minusSeconds(2)
            val modificationEntities = dbRun(
              entityAccess
                .newSlickQuery[EntityModificationEntity]()
                .filter(_.instant >= sinceInstant)
                .sortBy(m => (m.instant, m.instantNanos))
            )
            val allModifications = modificationEntities.toStream.map(_.modification).toVector

            // apply permissions filter
            allModifications.filter(entityPermissions.isAllowedToStream)
          }

          val firstModificationsWithToken: HydroPushSocketPacket =
            EntityModificationsWithToken(modifications, nextUpdateToken)
          val versionCheck: HydroPushSocketPacket =
            HydroPushSocketPacket.VersionCheck(versionString = AppVersion.versionString)

          Seq(packetToBytes(firstModificationsWithToken), packetToBytes(versionCheck))
        },
        transform = modificationsWithToken => {
          val filtered =
            if (modificationsWithToken.modifications.forall(entityPermissions.isAllowedToStream)) {
              // Optimization in case nothing needs to be filtered
              modificationsWithToken
            } else {
              modificationsWithToken.copy(
                modifications =
                  modificationsWithToken.modifications.filter(entityPermissions.isAllowedToStream)
              )
            }
          if (filtered.modifications.nonEmpty) {
            Some(packetToBytes(filtered))
          } else {
            None
          }
        },
      )

    val heartbeatBytes = packetToBytes(HydroPushSocketPacket.Heartbeat)
    val heartbeatSource: Source[Array[Byte], _] =
      Source.tick(initialDelay = heartbeatInterval, interval = heartbeatInterval, tick = heartbeatBytes)

    val out: Source[Array[Byte], _] =
      Source.combine(liveAndInitialSource, heartbeatSource)(Merge(_))

    Flow.fromSinkAndSourceCoupled(Sink.ignore, out)
  }

  // Note: This action manually implements what autowire normally does automatically. Unfortunately, autowire
  // doesn't seem to work for some reason.
  private def doScalaJsApiCall(path: String, argsMap: Map[String, ByteBuffer])(implicit
      user: User
  ): Array[Byte] = {
    val responseBuffer = scalaJsApiCaller(path, argsMap)

    val data: Array[Byte] = Array.ofDim[Byte](responseBuffer.remaining())
    responseBuffer.get(data)
    data
  }
}
object InternalApi {
  trait ScalaJsApiCaller {
    def apply(path: String, argsMap: Map[String, ByteBuffer])(implicit user: User): ByteBuffer
  }
}
