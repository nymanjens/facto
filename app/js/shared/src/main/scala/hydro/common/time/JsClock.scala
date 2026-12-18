package hydro.common.time

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime

import scala.scalajs.js

final class JsClock extends Clock {

  private var serverOffsetMillis: Long = 0L

  def calibrateToServerInstant(
      serverInstant: Instant,
      localReferenceInstant: Instant = Instant.now(),
  ): Unit = {
    serverOffsetMillis = Duration.between(localReferenceInstant, serverInstant).toMillis
  }

  override def now: LocalDateTime = {
    val jsDate = new js.Date(js.Date.now() + serverOffsetMillis.toDouble)
    val date = LocalDate.of(jsDate.getFullYear().toInt, jsDate.getMonth().toInt + 1, jsDate.getDate().toInt)
    val time = LocalTime.of(jsDate.getHours().toInt, jsDate.getMinutes().toInt, jsDate.getSeconds().toInt)
    LocalDateTime.of(date, time)
  }

  override def nowInstant: Instant = Instant.now().plusMillis(serverOffsetMillis)
}
