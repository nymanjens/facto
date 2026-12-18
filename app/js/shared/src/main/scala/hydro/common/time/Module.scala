package hydro.common.time

final class Module {

  lazy val jsClock: JsClock = new JsClock
  implicit lazy val clock: Clock = jsClock
}
