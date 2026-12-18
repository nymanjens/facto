package hydro.common.websocket

import java.nio.ByteBuffer
import java.util.concurrent.TimeoutException

import hydro.common.JsLoggingUtils.logExceptions
import hydro.common.ScalaUtils.toPromise
import org.scalajs.dom._

import scala.collection.mutable
import scala.concurrent.Future
import scala.concurrent.Promise
import scala.concurrent.duration._
import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue
import scala.scalajs.js
import scala.util.control.NonFatal

private[websocket] final class SerialWebsocketClient(websocketPath: String) {
  require(!websocketPath.startsWith("/"))

  private val requestTimeout: FiniteDuration = 30.seconds

  var openWebsocketPromise: Option[Promise[WebsocketClient[ByteBuffer]]] = None
  val responseMessagePromises: mutable.Buffer[Promise[ByteBuffer]] = mutable.Buffer()
  private var inFlightPromise: Option[Promise[ByteBuffer]] = None

  def sendAndReceive(request: ByteBuffer): Future[ByteBuffer] = {
    val lastMessagePromise: Option[Promise[_]] = responseMessagePromises.lastOption
    val thisMessagePromise: Promise[ByteBuffer] = Promise()
    responseMessagePromises += thisMessagePromise

    // Wait for the previous request to settle (even if it failed) before opening/sending on the socket
    val waitForPrevious: Future[Unit] = lastMessagePromise match {
      case Some(previousPromise) =>
        previousPromise.future.map(_ => (): Unit).recover { case NonFatal(e) =>
          console.log(s"  [$name] Previous request failed while waiting to send next request: $e")
          e.printStackTrace()
          (): Unit
        }
      case None =>
        Future.successful((): Unit)
    }

    waitForPrevious.flatMap { _ =>
      getOrOpenWebsocket().future
        .recoverWith { case NonFatal(e) =>
          responseMessagePromises -= thisMessagePromise
          thisMessagePromise.tryFailure(e)
          openWebsocketPromise = None
          Future.failed(e)
        }
        .flatMap { websocket =>
          inFlightPromise = Some(thisMessagePromise)
          val timeoutHandle = js.timers.setTimeout(requestTimeout) {
            logExceptions {
              if (!thisMessagePromise.isCompleted) {
                removeInFlightAndFail(
                  thisMessagePromise,
                  new TimeoutException(s"[$name] Request timed out after $requestTimeout"),
                )
                // Close the socket so a late response cannot desynchronize subsequent serial requests
                val oldOpen = openWebsocketPromise
                openWebsocketPromise = None
                oldOpen.foreach(_.future.foreach(_.close()))
              }
            }
          }

          try {
            logExceptions {
              websocket.send(request)
            }
          } catch {
            case NonFatal(e) =>
              js.timers.clearTimeout(timeoutHandle)
              removeInFlightAndFail(thisMessagePromise, e)
          }

          thisMessagePromise.future.andThen { case _ =>
            js.timers.clearTimeout(timeoutHandle)
          }
        }
    }
  }

  def backlogSize: Int = responseMessagePromises.size

  private def getOrOpenWebsocket(): Promise[WebsocketClient[ByteBuffer]] = {
    if (openWebsocketPromise.isEmpty || openWebsocketPromise.exists(_.future.value.exists(_.isFailure))) {
      openWebsocketPromise = Some(
        toPromise(
          WebsocketClient.open[ByteBuffer](
            name = name,
            websocketPath = websocketPath,
            onMessageReceived = onMessageReceived,
            onError = () => {
              openWebsocketPromise = None
              inFlightPromise.foreach(
                removeInFlightAndFail(_, new RuntimeException("Error from WebSocket"))
              )
            },
            onClose = () => {
              openWebsocketPromise = None
              inFlightPromise.foreach(
                removeInFlightAndFail(_, new RuntimeException("WebSocket was closed"))
              )
            },
          )
        )
      )
    }
    openWebsocketPromise.get
  }

  private def removeInFlightAndFail(promise: Promise[ByteBuffer], error: Throwable): Unit = {
    if (inFlightPromise.contains(promise)) {
      inFlightPromise = None
    }
    responseMessagePromises -= promise
    promise.tryFailure(error)
  }

  private def onMessageReceived(bytes: ByteBuffer): Unit = {
    inFlightPromise match {
      case Some(promise) if !promise.isCompleted =>
        inFlightPromise = None
        responseMessagePromises -= promise
        promise.trySuccess(bytes)
      case _ =>
        console.log(s"  [$name] Warning: Received message without in-flight request")
    }
  }

  private val websocketNumber: Int = {
    val result = SerialWebsocketClient.nextWebsocketNumber
    SerialWebsocketClient.nextWebsocketNumber += 1
    result
  }
  private def name: String = s"SerialWebSocket-$websocketNumber"
}
object SerialWebsocketClient {
  private var nextWebsocketNumber: Int = 1
}
