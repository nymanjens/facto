package hydro.flux.react.uielements

import hydro.common.I18n
import hydro.common.JsLoggingUtils.LogExceptionsCallback
import hydro.common.JsLoggingUtils.logExceptions
import japgolly.scalajs.react._
import japgolly.scalajs.react.vdom.html_<^._

import scala.concurrent.Future
import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue
import scala.scalajs.js
import scala.util.Failure
import scala.util.Success

final class WaitForFuture[V] {
  private val component = ScalaComponent
    .builder[Props](getClass.getSimpleName)
    .initialStateFromProps(props => State(input = props.futureInput.value.flatMap(_.toOption)))
    .backend(new Backend(_))
    .renderPS((_, props, state) =>
      state.input match {
        case Some(input) => props.inputToElement(input)
        case None        => props.waitingElement
      }
    )
    .componentWillMount($ => $.backend.willMount($.props))
    .componentWillReceiveProps($ => $.backend.willReceiveProps($.currentProps, $.nextProps))
    .componentWillUnmount($ => $.backend.willUnmount())
    .build

  // **************** API ****************//
  def apply(futureInput: Future[V], waitingElement: VdomElement = null)(
      inputToElement: V => VdomElement
  )(implicit i18n: I18n): VdomElement = {
    val resolvedWaitingElement = Option(waitingElement) getOrElse defaultWaitingElement
    futureInput.value match {
      case Some(Success(value)) => inputToElement(value)
      case Some(Failure(_))     => resolvedWaitingElement
      case None =>
        component.apply(
          Props(
            futureInput = futureInput,
            inputToElement = inputToElement,
            waitingElement = resolvedWaitingElement,
          )
        )
    }
  }

  private def defaultWaitingElement(implicit i18n: I18n): VdomElement =
    <.div(^.style := js.Dictionary("padding" -> "200px 0  500px 60px"), s"${i18n("app.loading")}...")

  // **************** Private inner types ****************//
  private case class Props(
      futureInput: Future[V],
      inputToElement: V => VdomElement,
      waitingElement: VdomElement,
  )
  private case class State(input: Option[V])

  private final class Backend($ : BackendScope[Props, State]) {
    private var isMounted: Boolean = false
    private var activeFuture: Future[V] = _

    def willMount(props: Props): Callback = LogExceptionsCallback {
      isMounted = true
      attachFuture(props.futureInput, resetState = false)
    }

    def willReceiveProps(currentProps: Props, nextProps: Props): Callback = LogExceptionsCallback {
      if (currentProps.futureInput ne nextProps.futureInput) {
        attachFuture(nextProps.futureInput, resetState = true)
      }
    }

    def willUnmount(): Callback = LogExceptionsCallback {
      isMounted = false
    }

    private def attachFuture(future: Future[V], resetState: Boolean): Unit = {
      activeFuture = future
      future.value match {
        case Some(Success(value)) =>
          if (isMounted && resetState) {
            $.modState(_.copy(input = Some(value))).runNow()
          }
        case Some(Failure(_)) =>
          if (isMounted && resetState) {
            $.modState(_.copy(input = None)).runNow()
          }
        case None =>
          if (isMounted && resetState) {
            $.modState(_.copy(input = None)).runNow()
          }
          future.foreach { input =>
            logExceptions {
              if (isMounted && (activeFuture eq future)) {
                $.modState(_.copy(input = Some(input))).runNow()
              }
            }
          }
      }
    }
  }
}
