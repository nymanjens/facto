package hydro.common.publisher

import org.reactivestreams.Publisher
import org.reactivestreams.Subscriber
import org.reactivestreams.Subscription
import play.api.Logger

import scala.collection.JavaConverters._
import scala.util.control.NonFatal

final class TriggerablePublisher[T] extends Publisher[T] {
  private val logger = Logger(getClass)

  private val subscribers: java.util.List[Subscriber[_ >: T]] =
    new java.util.concurrent.CopyOnWriteArrayList()

  override def subscribe(subscriber: Subscriber[_ >: T]): Unit = {
    subscribers.add(subscriber)
    try {
      subscriber.onSubscribe(new Subscription {
        override def request(n: Long): Unit = {}
        override def cancel(): Unit = {
          subscribers.remove(subscriber)
        }
      })
    } catch {
      case NonFatal(e) =>
        subscribers.remove(subscriber)
        logger.warn("Subscriber failed during onSubscribe; removing subscriber", e)
    }
  }

  def trigger(value: T): Unit = {
    for (s <- subscribers.asScala) {
      try {
        s.onNext(value)
      } catch {
        case NonFatal(e) =>
          logger.warn("Subscriber failed during onNext; continuing delivery to remaining subscribers", e)
      }
    }
  }

  def complete(): Unit = {
    for (s <- subscribers.asScala) {
      try {
        s.onComplete()
      } catch {
        case NonFatal(e) =>
          logger.warn("Subscriber failed during onComplete; continuing to remaining subscribers", e)
      }
    }
  }

  def subscriberCount: Int = subscribers.size()
}
