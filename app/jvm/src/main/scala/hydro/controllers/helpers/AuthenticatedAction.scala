package hydro.controllers.helpers

import java.time.Duration

import app.models.access.JvmEntityAccess
import app.models.access.ModelFields
import app.models.user.User
import hydro.common.time.Clock
import hydro.models.access.DbQueryImplicits._
import play.api.mvc._

import scala.concurrent.Future
import scala.util.Try

abstract class AuthenticatedAction[A](
    bodyParser: BodyParser[A],
    onUnauthorized: RequestHeader => Result = AuthenticatedAction.onUnauthorized,
)(implicit
    entityAccess: JvmEntityAccess,
    controllerComponents: ControllerComponents,
    playConfiguration: play.api.Configuration,
    clock: Clock,
) extends EssentialAction {

  private val delegate: EssentialAction = {
    Security.Authenticated(AuthenticatedAction.username, onUnauthorized) { username =>
      controllerComponents.actionBuilder.async(bodyParser) { request =>
        implicit val ec = controllerComponents.executionContext
        entityAccess.newQuerySync[User]().findOne(ModelFields.User.loginName === username) match {
          case Some(user) =>
            calculateResultAsync(user, request).map(AuthenticatedAction.maybeRefreshSession(_, request))
          case None =>
            Future.successful(onUnauthorized(request))
        }
      }
    }
  }

  override def apply(requestHeader: RequestHeader) = delegate.apply(requestHeader)

  def calculateResult(implicit user: User, request: Request[A]): Result =
    throw new UnsupportedOperationException("Must override calculateResult or calculateResultAsync")

  def calculateResultAsync(implicit user: User, request: Request[A]): Future[Result] =
    Future.successful(calculateResult)
}

object AuthenticatedAction {

  type UserAndRequestToResult[A] = User => Request[A] => Result
  type UserAndRequestToFutureResult[A] = User => Request[A] => Future[Result]

  private val usernameSessionKey = "username"
  private val lastSessionRefreshEpochSecondsKey = "lastRefresh"
  private val minSessionRefreshInterval: Duration = Duration.ofDays(1)

  def apply[A](bodyParser: BodyParser[A])(userAndRequestToResult: UserAndRequestToResult[A])(implicit
      entityAccess: JvmEntityAccess,
      controllerComponents: ControllerComponents,
      playConfiguration: play.api.Configuration,
      clock: Clock,
  ): AuthenticatedAction[A] = {
    new AuthenticatedAction[A](bodyParser) {
      override def calculateResult(implicit user: User, request: Request[A]): Result = {
        userAndRequestToResult(user)(request)
      }
    }
  }

  def apply(userAndRequestToResult: UserAndRequestToResult[AnyContent])(implicit
      entityAccess: JvmEntityAccess,
      controllerComponents: ControllerComponents,
      playConfiguration: play.api.Configuration,
      clock: Clock,
  ): AuthenticatedAction[AnyContent] = {
    apply(controllerComponents.parsers.defaultBodyParser)(userAndRequestToResult)
  }

  def forApi[A](bodyParser: BodyParser[A])(userAndRequestToResult: UserAndRequestToResult[A])(implicit
      entityAccess: JvmEntityAccess,
      controllerComponents: ControllerComponents,
      playConfiguration: play.api.Configuration,
      clock: Clock,
  ): AuthenticatedAction[A] = {
    new AuthenticatedAction[A](bodyParser, onUnauthorized = _ => Results.Unauthorized) {
      override def calculateResult(implicit user: User, request: Request[A]): Result = {
        userAndRequestToResult(user)(request)
      }
    }
  }

  def forApi(userAndRequestToResult: UserAndRequestToResult[AnyContent])(implicit
      entityAccess: JvmEntityAccess,
      controllerComponents: ControllerComponents,
      playConfiguration: play.api.Configuration,
      clock: Clock,
  ): AuthenticatedAction[AnyContent] = {
    forApi(controllerComponents.parsers.defaultBodyParser)(userAndRequestToResult)
  }

  def forApiAsync[A](bodyParser: BodyParser[A])(
      userAndRequestToResult: UserAndRequestToFutureResult[A]
  )(implicit
      entityAccess: JvmEntityAccess,
      controllerComponents: ControllerComponents,
      playConfiguration: play.api.Configuration,
      clock: Clock,
  ): AuthenticatedAction[A] = {
    new AuthenticatedAction[A](bodyParser, onUnauthorized = _ => Results.Unauthorized) {
      override def calculateResultAsync(implicit user: User, request: Request[A]): Future[Result] = {
        userAndRequestToResult(user)(request)
      }
    }
  }

  def requireAdminUser(userAndRequestToResult: UserAndRequestToResult[AnyContent])(implicit
      entityAccess: JvmEntityAccess,
      controllerComponents: ControllerComponents,
      playConfiguration: play.api.Configuration,
      clock: Clock,
  ): AuthenticatedAction[AnyContent] =
    AuthenticatedAction { user => request =>
      require(user.isAdmin)
      userAndRequestToResult(user)(request)
    }

  def requireAuthenticatedUser(request: RequestHeader)(implicit entityAccess: JvmEntityAccess): User = {
    val user = getAuthenticatedUser(request)
    require(user.isDefined, s"Request is not authenticated: $request")
    user.get
  }

  def getAuthenticatedUser(request: RequestHeader)(implicit entityAccess: JvmEntityAccess): Option[User] = {
    for {
      username <- AuthenticatedAction.username(request)
      user <- entityAccess.newQuerySync[User]().findOne(ModelFields.User.loginName === username)
    } yield user
  }

  def createSession(loginName: String)(implicit clock: Clock): Session =
    Session(
      Map(
        usernameSessionKey -> loginName,
        lastSessionRefreshEpochSecondsKey -> clock.nowInstant.getEpochSecond.toString,
      )
    )

  /**
   * Re-issues the session cookie at most once per `minSessionRefreshInterval` (1 day) so active users get
   * a sliding expiration window without re-signing cookies on every request.
   */
  def maybeRefreshSession(result: Result, request: RequestHeader)(implicit clock: Clock): Result = {
    if (result.newSession.isDefined) {
      result
    } else {
      val nowEpochSeconds = clock.nowInstant.getEpochSecond
      val lastRefreshEpochSeconds =
        request.session.get(lastSessionRefreshEpochSecondsKey).flatMap(s => Try(s.toLong).toOption)
      val shouldRefresh = lastRefreshEpochSeconds match {
        case Some(lastRefresh) =>
          nowEpochSeconds - lastRefresh >= minSessionRefreshInterval.getSeconds
        case None =>
          // Refresh pre-existing sessions that were created before sliding refresh was introduced
          true
      }
      if (shouldRefresh) {
        result.withSession(
          request.session + (lastSessionRefreshEpochSecondsKey -> nowEpochSeconds.toString)
        )
      } else {
        result
      }
    }
  }

  // **************** private helper methods **************** //
  private def username(request: RequestHeader): Option[String] = request.session.get(usernameSessionKey)

  private def onUnauthorized(request: RequestHeader): Result =
    Results.Redirect(hydro.controllers.routes.Auth.login(request.uri))
}
