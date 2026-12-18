package app.flux

import java.time.Duration
import java.time.Instant

import app.api.ScalaJsApiClient
import hydro.common.JsLoggingUtils.LogExceptionsCallback
import hydro.common.JsLoggingUtils.logExceptions
import hydro.common.JsLoggingUtils.logFailure
import hydro.common.UpdateTokens
import hydro.flux.react.uielements.Bootstrap
import hydro.flux.react.uielements.Bootstrap.Variant
import japgolly.scalajs.react._
import japgolly.scalajs.react.vdom.html_<^._
import org.scalajs.dom
import org.scalajs.dom.console

import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue
import scala.scalajs.js
import scala.util.Failure
import scala.util.Success
import scala.util.Try
import scala.util.control.NonFatal

object ClientApp {

  def main(): Unit = {
    console.log("  Application starting")

    // create stylesheet
    //GlobalStyles.addToDocument()

    val commonTimeModule = new hydro.common.time.Module
    val apiModule = new app.api.Module

    loadInitialDataAndMount(commonTimeModule, apiModule.scalaJsApiClient)
  }

  private def loadInitialDataAndMount(
      commonTimeModule: hydro.common.time.Module,
      scalaJsApiClient: ScalaJsApiClient,
  ): Unit = {
    implicit val clock = commonTimeModule.clock
    implicit val apiClient = scalaJsApiClient

    val initialDataRequestStart = Instant.now()
    logFailure(scalaJsApiClient.getInitialData()).onComplete {
      case Success(initialDataResponse) =>
        val initialDataRequestEnd = Instant.now()

        Try {
          val serverInstant = UpdateTokens.toInstant(initialDataResponse.nextUpdateToken)
          val halfRttMillis =
            Duration.between(initialDataRequestStart, initialDataRequestEnd).toMillis / 2L
          val estimatedLocalInstant = initialDataRequestStart.plusMillis(halfRttMillis)
          commonTimeModule.jsClock.calibrateToServerInstant(
            serverInstant = serverInstant,
            localReferenceInstant = estimatedLocalInstant,
          )
        }.failed.foreach { t =>
          console.log(s"  Failed to calibrate clock against server UpdateToken: $t")
          t.printStackTrace()
        }

        try {
          logExceptions {
            implicit val response = initialDataResponse
            implicit val globalModule = new ClientAppModule()

            // tell React to render the router in the document body
            globalModule.router().renderIntoDOM(dom.document.getElementById("root"))
          }
        } catch {
          case NonFatal(t) =>
            renderStartupError(t, onRetry = () => retryLoad(commonTimeModule, scalaJsApiClient))
        }

      case Failure(_: ScalaJsApiClient.UnauthorizedException) =>
        val currentLocation =
          dom.window.location.pathname + dom.window.location.search + dom.window.location.hash
        dom.window.location.href = s"/login/?returnTo=${js.URIUtils.encodeURIComponent(currentLocation)}"

      case Failure(t) =>
        renderStartupError(t, onRetry = () => retryLoad(commonTimeModule, scalaJsApiClient))
    }
  }

  private def retryLoad(
      commonTimeModule: hydro.common.time.Module,
      scalaJsApiClient: ScalaJsApiClient,
  ): Unit = {
    <.div(
      ^.className := "loading",
      <.div(^.className := "loading-message", "Loading...."),
    ).renderIntoDOM(dom.document.getElementById("root"))
    loadInitialDataAndMount(commonTimeModule, scalaJsApiClient)
  }

  private def renderStartupError(error: Throwable, onRetry: () => Unit): Unit = logExceptions {
    val errorDetail = Option(error.getMessage).filter(_.nonEmpty).getOrElse(error.getClass.getSimpleName)
    <.div(
      ^.className := "container",
      ^.style := js.Dictionary("maxWidth" -> "520px", "marginTop" -> "80px"),
      Bootstrap.Alert(variant = Variant.danger)(
        <.h4("Unable to load application"),
        <.p(
          "Could not connect to the server to load initial data. Please check your connection and try again."
        ),
        <.p(^.style := js.Dictionary("fontSize" -> "12px", "opacity" -> "0.8"), errorDetail),
        Bootstrap.Button(variant = Variant.primary)(
          ^.onClick ==> { (e: ReactEvent) =>
            LogExceptionsCallback {
              e.preventDefault()
              onRetry()
            }
          },
          "Retry",
        ),
      ),
    ).renderIntoDOM(dom.document.getElementById("root"))
  }
}
