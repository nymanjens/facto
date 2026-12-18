package hydro.flux.react.uielements

import hydro.common.I18n
import hydro.common.JsLoggingUtils.LogExceptionsCallback
import hydro.common.JsLoggingUtils.logExceptions
import hydro.flux.react.HydroReactComponent
import hydro.flux.react.uielements.Bootstrap.Variant
import hydro.flux.stores.ApplicationIsOnlineStore
import hydro.models.access.HydroPushSocketClientFactory
import japgolly.scalajs.react._
import japgolly.scalajs.react.vdom.html_<^._

import scala.scalajs.js

final class ApplicationDisconnectedIcon(implicit
    applicationIsOnlineStore: ApplicationIsOnlineStore,
    hydroPushSocketClientFactory: HydroPushSocketClientFactory,
    i18n: I18n,
) extends HydroReactComponent {

  // **************** API ****************//
  def apply(): VdomElement = {
    component((): Unit)
  }

  // **************** Implementation of HydroReactComponent methods ****************//
  override protected val config = ComponentConfig(backendConstructor = new Backend(_), initialState = State())
    .withStateStoresDependency(
      applicationIsOnlineStore,
      _.copy(isDisconnected = !applicationIsOnlineStore.state.isOnline),
    )

  // **************** Implementation of HydroReactComponent types ****************//
  protected type Props = Unit
  protected case class State(isDisconnected: Boolean = false)

  protected class Backend($ : BackendScope[Props, State]) extends BackendBase($) {

    override def render(props: Props, state: State): VdomElement = logExceptions {
      state.isDisconnected match {
        case true =>
          Bootstrap.NavbarBrand(tag = <.a)(
            ^.href := "#",
            ^.style := js.Dictionary("cursor" -> "pointer", "color" -> "#d9534f"),
            ^.title := i18n("app.offline"),
            ^.onClick ==> { (e: ReactEvent) =>
              LogExceptionsCallback {
                e.preventDefault()
                hydroPushSocketClientFactory.reconnectNow()
              }
            },
            Bootstrap.FontAwesomeIcon("chain-broken"),
            " ",
            Bootstrap.Label(variant = Variant.danger)(i18n("app.offline")),
          )
        case false =>
          <.span()
      }
    }
  }
}
