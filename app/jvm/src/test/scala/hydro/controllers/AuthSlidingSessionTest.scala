package hydro.controllers

import java.time.Duration
import java.time.Instant

import app.common.testing._
import app.models.access.JvmEntityAccess
import app.models.user.Users
import com.google.inject._
import hydro.common.ValidatingYamlParser
import hydro.common.testing._
import hydro.controllers.helpers.AuthenticatedAction
import org.junit.runner._
import org.specs2.runner._
import org.yaml.snakeyaml.constructor.ConstructorException
import play.api.Configuration
import play.api.Environment
import play.api.libs.mailer.Email
import play.api.libs.mailer.MailerClient
import play.api.mvc.ControllerComponents
import play.api.mvc.Results
import play.api.test._
import play.api.test.Helpers._

import scala.concurrent.Future

@RunWith(classOf[JUnitRunner])
class AuthSlidingSessionTest extends HookedSpecification {

  @Inject implicit private val entityAccess: JvmEntityAccess = null
  @Inject implicit private val clock: FakeClock = null
  @Inject implicit private val playConfiguration: Configuration = null

  private val baseInstant = Instant.ofEpochSecond(1700000000L)

  override def before() = {
    Guice.createInjector(new TestModule).injectMembers(this)
    clock.setNowInstant(baseInstant)
  }

  private def createAuthController(cc: ControllerComponents): Auth = {
    val stubMailerClient = new MailerClient {
      override def send(data: Email): String = ""
    }
    new Auth()(
      messagesApi = cc.messagesApi,
      components = cc,
      clock = clock,
      entityAccess = entityAccess,
      playConfiguration = playConfiguration,
      env = Environment.simple(),
      mailerClient = stubMailerClient,
    )
  }

  "AuthenticatedAction refreshes session at most once per day" in new WithApplication {
    implicit val mat = app.materializer
    implicit val cc: ControllerComponents = Helpers.stubControllerComponents()
    TestUtils.persist(Users.createUser(loginName = "alice", password = "pw", name = "Alice"))

    val action = AuthenticatedAction { implicit user => implicit request =>
      Results.Ok(user.loginName)
    }

    val initialSession = AuthenticatedAction.createSession("alice")
    initialSession.get("username") mustEqual Some("alice")
    initialSession.get("lastRefresh") mustEqual Some(baseInstant.getEpochSecond.toString)

    // Within 24h: no new session cookie should be emitted
    clock.setNowInstant(baseInstant.plus(Duration.ofHours(23)))
    val resultWithinDay =
      Helpers.await(call(action, FakeRequest(GET, "/app/").withSession(initialSession.data.toSeq: _*)))
    resultWithinDay.header.status mustEqual OK
    resultWithinDay.newSession mustEqual None

    // At 24h: session should be refreshed with the updated timestamp
    val nextDay = baseInstant.plus(Duration.ofHours(24))
    clock.setNowInstant(nextDay)
    val resultNextDay =
      Helpers.await(call(action, FakeRequest(GET, "/app/").withSession(initialSession.data.toSeq: _*)))
    resultNextDay.header.status mustEqual OK
    resultNextDay.newSession must beSome
    resultNextDay.newSession.get.get("username") mustEqual Some("alice")
    resultNextDay.newSession.get.get("lastRefresh") mustEqual Some(nextDay.getEpochSecond.toString)
  }

  "AuthenticatedAction immediately refreshes legacy session lacking lastRefresh" in new WithApplication {
    implicit val mat = app.materializer
    implicit val cc: ControllerComponents = Helpers.stubControllerComponents()
    TestUtils.persist(Users.createUser(loginName = "alice", password = "pw", name = "Alice"))

    val action = AuthenticatedAction { implicit user => implicit request =>
      Results.Ok(user.loginName)
    }

    val result = Helpers.await(call(action, FakeRequest(GET, "/app/").withSession("username" -> "alice")))
    result.header.status mustEqual OK
    result.newSession must beSome
    result.newSession.get.get("username") mustEqual Some("alice")
    result.newSession.get.get("lastRefresh") mustEqual Some(baseInstant.getEpochSecond.toString)
  }

  "AuthenticatedAction does not overwrite an explicit newSession" in new WithApplication {
    implicit val mat = app.materializer
    implicit val cc: ControllerComponents = Helpers.stubControllerComponents()
    TestUtils.persist(Users.createUser(loginName = "alice", password = "pw", name = "Alice"))

    val action = AuthenticatedAction { implicit user => implicit request =>
      Results.Ok("cleared").withNewSession
    }

    val result = Helpers.await(call(action, FakeRequest(GET, "/app/").withSession("username" -> "alice")))
    result.header.status mustEqual OK
    result.newSession must beSome
    result.newSession.get.isEmpty mustEqual true
  }

  "AuthenticatedAction.forApi and forApiAsync return 401 when unauthenticated" in new WithApplication {
    implicit val mat = app.materializer
    implicit val cc: ControllerComponents = Helpers.stubControllerComponents()
    TestUtils.persist(Users.createUser(loginName = "alice", password = "pw", name = "Alice"))

    val syncApiAction = AuthenticatedAction.forApi { implicit user => implicit request =>
      Results.Ok(user.loginName)
    }
    val asyncApiAction = AuthenticatedAction.forApiAsync(cc.parsers.defaultBodyParser) {
      implicit user => implicit request =>
        Future.successful(Results.Ok(user.loginName))
    }

    // Missing session -> 401 Unauthorized (not 303 Redirect)
    Helpers.await(call(syncApiAction, FakeRequest(GET, "/scalajsapi/test"))).header.status mustEqual
      UNAUTHORIZED
    Helpers.await(call(asyncApiAction, FakeRequest(GET, "/scalajsapi/test"))).header.status mustEqual
      UNAUTHORIZED

    // Unknown user in session -> 401 Unauthorized
    Helpers
      .await(call(asyncApiAction, FakeRequest(GET, "/scalajsapi/test").withSession("username" -> "ghost")))
      .header
      .status mustEqual UNAUTHORIZED

    // Valid session -> 200 OK
    val authed = Helpers.await(
      call(asyncApiAction, FakeRequest(GET, "/scalajsapi/test").withSession("username" -> "alice"))
    )
    authed.header.status mustEqual OK
    contentAsString(Future.successful(authed)) mustEqual "alice"
  }

  "StandardActions.validateApplicationSecret uses constant-time check and does not leak secret" in {
    val config: Configuration = Configuration("play.http.secret.key" -> "super-secret-value-123")

    StandardActions.validateApplicationSecret("super-secret-value-123")(config)

    val thrown =
      try {
        StandardActions.validateApplicationSecret("wrong-attempt-456")(config)
        failure("Expected IllegalArgumentException")
        ""
      } catch {
        case e: IllegalArgumentException => e.getMessage
      }
    thrown must contain("Invalid application secret")
    thrown must not(contain("super-secret-value-123"))
    thrown must not(contain("wrong-attempt-456"))
  }

  "StandardActions.clearOldEntityModifications counts and deletes old modifications" in new WithApplication {
    implicit val mat = app.materializer
    val cc = Helpers.stubControllerComponents()
    val secret = "test-secret-key"
    val testConfig = Configuration("play.http.secret.key" -> secret)
    val standardActions = new StandardActions()(
      messagesApi = cc.messagesApi,
      components = cc,
      entityAccess = entityAccess,
      playConfiguration = testConfig,
      env = Environment.simple(),
      clock = clock,
    )

    // Persist one old user (200 days ago) and one recent user (today)
    clock.setNowInstant(baseInstant.minus(Duration.ofDays(200)))
    TestUtils.persist(Users.createUser(loginName = "olduser", password = "pw", name = "Old"))
    clock.setNowInstant(baseInstant)
    TestUtils.persist(Users.createUser(loginName = "newuser", password = "pw", name = "New"))

    val dryResult =
      Helpers.await(call(standardActions.clearOldEntityModifications("dry", secret), FakeRequest()))
    dryResult.header.status mustEqual OK
    val dryBody = contentAsString(Future.successful(dryResult))
    dryBody must contain("Total number of entity modifications: 2")
    dryBody must contain("Number of entity modifications to be removed: 1")

    val wetResult =
      Helpers.await(call(standardActions.clearOldEntityModifications("wet", secret), FakeRequest()))
    wetResult.header.status mustEqual OK
    val wetBody = contentAsString(Future.successful(wetResult))
    wetBody must contain("Successfully removed 1 old modifications")
  }

  "ValidatingYamlParser rejects arbitrary Java class instantiation" in {
    ValidatingYamlParser.parse("hello", ValidatingYamlParser.ParsableValue.StringValue) mustEqual "hello"
    ValidatingYamlParser.parse(
      "!!java.lang.StringBuilder []",
      ValidatingYamlParser.ParsableValue.StringValue,
    ) must throwA[ConstructorException]
  }

  "Auth.amILoggedIn refreshes session at most once per day and ignores unauthenticated requests" in
    new WithApplication {
      implicit val mat = app.materializer
      val cc = Helpers.stubControllerComponents()
      val auth = createAuthController(cc)
      TestUtils.persist(Users.createUser(loginName = "alice", password = "pw", name = "Alice"))

      // Unauthenticated request returns "false" with no session cookie
      val unauthResult = Helpers.await(call(auth.amILoggedIn, FakeRequest(GET, "/loggedin/")))
      contentAsString(scala.concurrent.Future.successful(unauthResult)) mustEqual "false"
      unauthResult.newSession mustEqual None

      // Authenticated within 24h returns "true" without refreshing
      val initialSession = AuthenticatedAction.createSession("alice")
      clock.setNowInstant(baseInstant.plus(Duration.ofHours(12)))
      val withinDayResult = Helpers.await(
        call(auth.amILoggedIn, FakeRequest(GET, "/loggedin/").withSession(initialSession.data.toSeq: _*))
      )
      contentAsString(scala.concurrent.Future.successful(withinDayResult)) mustEqual "true"
      withinDayResult.newSession mustEqual None

      // Authenticated after 24h returns "true" with refreshed session
      val nextDay = baseInstant.plus(Duration.ofHours(25))
      clock.setNowInstant(nextDay)
      val nextDayResult = Helpers.await(
        call(auth.amILoggedIn, FakeRequest(GET, "/loggedin/").withSession(initialSession.data.toSeq: _*))
      )
      contentAsString(scala.concurrent.Future.successful(nextDayResult)) mustEqual "true"
      nextDayResult.newSession must beSome
      nextDayResult.newSession.get.get("username") mustEqual Some("alice")
      nextDayResult.newSession.get.get("lastRefresh") mustEqual Some(nextDay.getEpochSecond.toString)
    }
}
