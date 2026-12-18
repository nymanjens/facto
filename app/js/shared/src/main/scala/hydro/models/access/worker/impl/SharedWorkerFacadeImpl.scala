package hydro.models.access.worker.impl

import hydro.models.access.worker.JsWorkerClientFacade
import hydro.models.access.worker.JsWorkerClientFacade.JsWorkerClient
import hydro.models.access.worker.JsWorkerServerFacade
import hydro.models.access.worker.JsWorkerServerFacade.WorkerScriptLogic
import org.scalajs.dom
import org.scalajs.dom.MessagePort
import org.scalajs.dom.experimental.serviceworkers.ExtendableMessageEvent
import org.scalajs.dom.experimental.sharedworkers.SharedWorker
import org.scalajs.dom.experimental.sharedworkers.SharedWorkerGlobalScope

import scala.collection.mutable
import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue
import scala.scalajs.js
import scala.util.control.NonFatal

private[worker] object SharedWorkerFacadeImpl extends JsWorkerClientFacade with JsWorkerServerFacade {

  private val disconnectControlMessage = "__hydro_shared_worker_port_disconnect__"

  override def setUpClient(scriptUrl: String, onMessage: js.Any => Unit): JsWorkerClient = {
    println("  Setting up SharedWorker client...")

    val worker = new SharedWorker(scriptUrl)
    worker.port.onmessage = (event: dom.MessageEvent) => {
      onMessage(event.data.asInstanceOf[js.Any])
    }
    worker.port.start()

    var disconnected = false
    def disconnectPort(): Unit = {
      if (!disconnected) {
        disconnected = true
        try {
          worker.port.postMessage(disconnectControlMessage)
          worker.port.close()
        } catch {
          case NonFatal(e) =>
            println(s"  Failed to disconnect SharedWorker port: $e")
            e.printStackTrace()
        }
      }
    }

    dom.window.addEventListener(
      "pagehide",
      (event: dom.Event) => {
        val persisted =
          event.asInstanceOf[js.Dynamic].persisted.asInstanceOf[js.UndefOr[Boolean]].getOrElse(false)
        if (!persisted) {
          disconnectPort()
        }
      },
    )
    dom.window.addEventListener("unload", (_: dom.Event) => disconnectPort())

    println("  Setting up SharedWorker client: Done")

    new JsWorkerClient {
      override def postMessage(message: js.Any): Unit = worker.port.postMessage(message)
    }
  }

  override def setUpFromWorkerScript(workerScriptLogic: WorkerScriptLogic): Unit = {
    println("  Setting up SharedWorker server...")

    val connectedPorts: mutable.Buffer[MessagePort] = mutable.Buffer()

    def removeAndClosePort(port: MessagePort): Unit = {
      connectedPorts -= port
      try {
        port.close()
      } catch {
        case NonFatal(e) =>
          println(s"  Failed to close SharedWorker port: $e")
          e.printStackTrace()
      }
    }

    def onMessage(senderPort: MessagePort)(msg: dom.MessageEvent): Unit = {
      if (msg.data == disconnectControlMessage) {
        removeAndClosePort(senderPort)
      } else {
        workerScriptLogic.onMessage(msg.data.asInstanceOf[js.Any]) foreach { response =>
          try {
            senderPort.postMessage(message = response.response)
          } catch {
            case NonFatal(e) =>
              println(s"  Failed to post response to SharedWorker port; removing port: $e")
              e.printStackTrace()
              removeAndClosePort(senderPort)
          }

          if (!js.isUndefined(response.responseToBroadcastToOtherPorts)) {
            for {
              port <- connectedPorts.toVector
              if port != senderPort
            } {
              try {
                port.postMessage(response.responseToBroadcastToOtherPorts)
              } catch {
                case NonFatal(e) =>
                  println(s"  Failed to broadcast response to SharedWorker port; removing port: $e")
                  e.printStackTrace()
                  removeAndClosePort(port)
              }
            }
          }
        }
      }
    }

    SharedWorkerGlobalScope.self.addEventListener(
      "connect",
      (connectEvent: ExtendableMessageEvent) => {
        val port: MessagePort = connectEvent.ports(0)
        connectedPorts.append(port)
        port.addEventListener("message", onMessage(senderPort = port))
        port.start()
      },
    )

    println("  Setting up SharedWorker server: Done")
  }

}
