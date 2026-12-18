package hydro.flux.action

import app.common.testing.TestObjects.testUserPrototype
import utest._

import scala.async.Async.async
import scala.async.Async.await
import scala.collection.mutable
import scala.concurrent.Future
import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue

object DispatcherTest extends TestSuite {

  override def tests = TestSuite {
    val dispatcher: Dispatcher.Impl = new Dispatcher.Impl()
    val testAction = StandardActions.UpsertUser(testUserPrototype)

    "dispatches actions to listeners, including Done action" - async {
      val dispatchedActions: mutable.Buffer[Action] = mutable.Buffer()
      dispatcher.registerAsync(action => {
        dispatchedActions += action
        Future.successful((): Unit)
      })

      await(dispatcher.dispatch(testAction))

      dispatchedActions ==> mutable.Buffer(testAction, StandardActions.Done(testAction))
    }

    "does not allow dispatching during the sync part of a callback" - async {
      var dispatched = false
      dispatcher.registerAsync(action => {
        try {
          dispatcher.dispatch(testAction)
          throw new java.lang.AssertionError("expected IllegalArgumentException")
        } catch {
          case e: IllegalArgumentException => // expected
        }
        dispatched = true
        Future.successful((): Unit)
      })

      await(dispatcher.dispatch(testAction))

      dispatched ==> true
    }

    "recovers isDispatching after a callback throws synchronously" - async {
      var shouldThrow = true
      val dispatchedActions: mutable.Buffer[Action] = mutable.Buffer()
      dispatcher.registerAsync(action => {
        if (shouldThrow) {
          shouldThrow = false
          throw new RuntimeException("boom")
        }
        dispatchedActions += action
        Future.successful((): Unit)
      })

      try {
        dispatcher.dispatch(testAction)
        throw new java.lang.AssertionError("expected RuntimeException")
      } catch {
        case _: RuntimeException => // expected
      }

      // Subsequent dispatch must succeed rather than failing with isDispatching == true
      await(dispatcher.dispatch(testAction))
      dispatchedActions ==> mutable.Buffer(testAction, StandardActions.Done(testAction))
    }

    "StateStore recovers isCallingListeners after a listener throws" - {
      val store = new TestStateStore()
      var shouldThrow = true
      var updatesReceived = 0
      store.register(() => {
        if (shouldThrow) {
          shouldThrow = false
          throw new RuntimeException("listener boom")
        }
        updatesReceived += 1
      })

      try {
        store.set(1)
        throw new java.lang.AssertionError("expected RuntimeException")
      } catch {
        case _: RuntimeException => // expected
      }

      // Subsequent state updates and registrations must succeed
      store.set(2)
      updatesReceived ==> 1
    }
  }

  private final class TestStateStore extends hydro.flux.stores.StateStore[Int] {
    private var value = 0
    override def state: Int = value
    def set(newValue: Int): Unit = {
      value = newValue
      invokeStateUpdateListeners()
    }
  }
}
