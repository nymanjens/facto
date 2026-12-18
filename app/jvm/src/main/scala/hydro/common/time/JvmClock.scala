package hydro.common.time

import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicReference

final class JvmClock(zone: ZoneId) extends Clock {

  private val lastInstant: AtomicReference[Instant] = new AtomicReference(Instant.now())

  override def now = {
    val date = LocalDate.now(zone)
    val time = LocalTime.now(zone)
    LocalDateTime.of(date, time)
  }

  override def nowInstant: Instant = {
    lastInstant.updateAndGet { prev =>
      val current = Instant.now()
      if (current.isAfter(prev)) current else prev.plusNanos(1)
    }
  }
}
