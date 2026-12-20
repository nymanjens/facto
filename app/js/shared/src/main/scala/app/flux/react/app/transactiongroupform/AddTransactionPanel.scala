package app.flux.react.app.transactiongroupform

import hydro.common.I18n
import hydro.common.JsLoggingUtils.logExceptions
import hydro.flux.react.uielements.Bootstrap
import hydro.flux.react.uielements.Bootstrap.Variant
import japgolly.scalajs.react._
import japgolly.scalajs.react.vdom.html_<^._

private[transactiongroupform] final class AddTransactionPanel(implicit i18n: I18n) {

  private val component = ScalaComponent
    .builder[Props](getClass.getSimpleName)
    .renderP((_, props) =>
      logExceptions {
        <.div(
          ^.className := "transaction-panel-cell add-transaction-button-holder",
          Bootstrap.Panel()(
            Bootstrap.PanelHeading(<.span(i18n("app.new-transaction"))),
            Bootstrap.PanelBody(
              <.table(
                <.tbody(
                  <.tr(
                    <.td(
                      Bootstrap.Button(Variant.primary)(
                        ^.className := "btn-huge add-transaction-button",
                        ^.onClick --> props.onClick,
                        Bootstrap.Glyphicon("plus")(
                          ^.aria.hidden := true
                        ),
                      )
                    )
                  )
                )
              )
            ),
          ),
        )
      }
    )
    .build

  // **************** API ****************//
  def apply(onClick: Callback): VdomElement = {
    component(Props(onClick))
  }

  // **************** Private inner types ****************//
  private case class Props(onClick: Callback)
}
