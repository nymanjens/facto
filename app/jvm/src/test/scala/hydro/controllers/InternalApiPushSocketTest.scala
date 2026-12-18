package hydro.controllers

import java.nio.ByteBuffer
import java.time.Instant

import akka.stream.scaladsl.Keep
import akka.stream.scaladsl.Sink
import akka.stream.scaladsl.Source
import app.api.Picklers._
import app.api.ScalaJsApi.HydroPushSocketPacket
import app.api.ScalaJsApi.HydroPushSocketPacket.EntityModificationsWithToken
import app.common.testing._
import app.models.access.JvmEntityAccess
import app.models.user.User
import app.models.user.Users
import boopickle.Default._
import com.google.inject._
import hydro.api.EntityPermissions
import hydro.common.UpdateTokens.toUpdateToken
import hydro.common.publisher.Publishers
import hydro.common.publisher.TriggerablePublisher
import hydro.common.testing._
import hydro.controllers.InternalApi.ScalaJsApiCaller
import hydro.controllers.helpers.AuthenticatedAction
import org.junit.runner._
import org.reactivestreams.Subscriber
import org.reactivestreams.Subscription
import org.specs2.runner._
import play.api.Configuration
import play.api.Environment
import play.api.http.websocket.BinaryMessage
import play.api.mvc.ControllerComponents
import play.api.test._
import play.api.test.Helpers._

import scala.collection.immutable.Seq
import scala.collection.mutable
import scala.concurrent.Await
import scala.concurrent.duration._

@RunWith(classOf[JUnitRunner])
class InternalApiPushSocketTest extends HookedSpecification {

  @Inject implicit private val entityAccess: JvmEntityAccess = null
  @Inject implicit private val clock: FakeClock = null
  @Inject implicit private val playConfiguration: Configuration = null

  private val baseInstant = Instant.ofEpochSecond(1700000000L)

  override def before() = {
    Guice.createInjector(new TestModule).injectMembers(this)
    clock.setNowInstant(baseInstant)
  }

  private def createInternalApi(cc: ControllerComponents): InternalApi = {
    val dummyCaller = new ScalaJsApiCaller {
      override def apply(path: String, argsMap: Map[String, ByteBuffer])(implicit user: User): ByteBuffer =
        ByteBuffer.allocate(0)
    }
    new InternalApi()(
      messagesApi = cc.messagesApi,
      components = cc,
      clock = clock,
      entityAccess = entityAccess,
      entityPermissions = EntityPermissions.DefaultImpl,
      scalaJsApiServerFactory = null,
      playConfiguration = playConfiguration,
      env = Environment.simple(),
      scalaJsApiCaller = dummyCaller,
    )
  }

  "InternalApi WebSockets" should {
    "return 401 Unauthorized when unauthenticated" in new WithApplication {
      val cc = Helpers.stubControllerComponents()
      val controller = createInternalApi(cc)
      val token = toUpdateToken(baseInstant)

      val unauthPush = Helpers.await(
        controller.hydroPushSocketWebsocket(token)(FakeRequest(GET, s"/websocket/hydropush/$token/"))
      )
      unauthPush must beLeft
      unauthPush.left.get.header.status mustEqual UNAUTHORIZED

      val unauthApi = Helpers.await(
        controller.scalaJsApiWebsocket(FakeRequest(GET, "/websocket/scalajsapi/"))
      )
      unauthApi must beLeft
      unauthApi.left.get.header.status mustEqual UNAUTHORIZED
    }

    "stream initial snapshot, heartbeats, and live entity modifications together in Akka Streams" in
      new WithApplication {
        implicit val mat = app.materializer
        val cc = Helpers.stubControllerComponents()
        val controller = createInternalApi(cc)

        val alice = TestUtils.persist(Users.createUser(loginName = "alice", password = "pw", name = "Alice"))

        val sinceToken = toUpdateToken(baseInstant.plusSeconds(1))
        val publisher = entityAccess.entityModificationPublisher
          .asInstanceOf[TriggerablePublisher[EntityModificationsWithToken]]
        val baselineSubscribers = publisher.subscriberCount

        val flow = controller.buildHydroPushSocketFlow(
          updateToken = sinceToken,
          heartbeatInterval = 100.milliseconds,
        )(alice)

        // Subscribing happens synchronously when building the flow
        publisher.subscriberCount mustEqual baselineSubscribers + 1

        val (closePromise, packetsFuture) = Source
          .maybe[Array[Byte]]
          .via(flow)
          .map(bytes => Unpickle[HydroPushSocketPacket].fromBytes(ByteBuffer.wrap(bytes)))
          .take(4)
          .toMat(Sink.seq)(Keep.both)
          .run()

        // Trigger a live modification while heartbeats are also ticking
        clock.setNowInstant(baseInstant.plusSeconds(5))
        val liveUser = TestUtils.persist(Users.createUser(loginName = "bob", password = "pw", name = "Bob"))

        val packets = Await.result(packetsFuture, 5.seconds)
        closePromise.trySuccess(None)

        packets.size mustEqual 4
        packets.exists {
          case HydroPushSocketPacket.Heartbeat => true
          case _                               => false
        } mustEqual true
        packets.exists {
          case HydroPushSocketPacket.VersionCheck(_) => true
          case _                                     => false
        } mustEqual true
        packets.exists {
          case EntityModificationsWithToken(mods, _) => mods.exists(_.entityId == liveUser.id)
          case _                                     => false
        } mustEqual true

        // After stream completes/cancels, subscriber must be cleaned up
        eventually(retries = 20, sleep = 50.milliseconds) {
          publisher.subscriberCount mustEqual baselineSubscribers
        }
      }

    "include modifications within the 2-second query safety margin" in new WithApplication {
      implicit val mat = app.materializer
      val cc = Helpers.stubControllerComponents()
      val controller = createInternalApi(cc)

      TestUtils.persist(Users.createUser(loginName = "alice", password = "pw", name = "Alice"))

      // Persist an entity 1 second before the updateToken (simulating sub-second MySQL truncation boundary)
      clock.setNowInstant(baseInstant.plusSeconds(10))
      val boundaryUser =
        TestUtils.persist(Users.createUser(loginName = "boundary", password = "pw", name = "Boundary"))

      val session = AuthenticatedAction.createSession("alice")
      val token = toUpdateToken(baseInstant.plusSeconds(11))
      val authWs = Helpers.await(
        controller.hydroPushSocketWebsocket(token)(
          FakeRequest(GET, s"/websocket/hydropush/$token/").withSession(session.data.toSeq: _*)
        )
      )
      authWs must beRight

      val firstPacketFuture = Source
        .maybe[play.api.http.websocket.Message]
        .via(authWs.right.get)
        .collect { case BinaryMessage(data) =>
          Unpickle[HydroPushSocketPacket].fromBytes(data.asByteBuffer)
        }
        .take(1)
        .runWith(Sink.head)

      val firstPacket = Await.result(firstPacketFuture, 5.seconds)
      firstPacket must beAnInstanceOf[EntityModificationsWithToken]
      val mods = firstPacket.asInstanceOf[EntityModificationsWithToken].modifications
      mods.exists(_.entityId == boundaryUser.id) mustEqual true
    }
  }

  "TriggerablePublisher" should {
    "continue delivering to remaining subscribers when one subscriber throws" in {
      val publisher = new TriggerablePublisher[String]()
      val received = mutable.Buffer[String]()

      publisher.subscribe(new Subscriber[String] {
        override def onSubscribe(s: Subscription): Unit = {}
        override def onNext(t: String): Unit = throw new RuntimeException("boom")
        override def onError(t: Throwable): Unit = {}
        override def onComplete(): Unit = throw new RuntimeException("boom complete")
      })

      publisher.subscribe(new Subscriber[String] {
        override def onSubscribe(s: Subscription): Unit = {}
        override def onNext(t: String): Unit = received += t
        override def onError(t: Throwable): Unit = {}
        override def onComplete(): Unit = received += "COMPLETED"
      })

      publisher.trigger("hello")
      publisher.complete()

      received.toVector mustEqual Vector("hello", "COMPLETED")
    }
  }

  "Publishers.toBoundedSourceWithInitialSnapshot" should {
    "cancel upstream subscription on buffer overflow even if never materialized" in {
      val publisher = new TriggerablePublisher[Int]()

      val _ = Publishers.toBoundedSourceWithInitialSnapshot[Int, Int](
        publisher = publisher,
        initialElements = () => Seq(0),
        transform = Some(_),
        bufferSize = 3,
      )

      publisher.subscriberCount mustEqual 1

      publisher.trigger(1)
      publisher.trigger(2)
      publisher.trigger(3)
      publisher.subscriberCount mustEqual 1

      // 4th buffered element overflows bufferSize=3 and immediately cancels upstream
      publisher.trigger(4)
      publisher.subscriberCount mustEqual 0
    }
  }
}
