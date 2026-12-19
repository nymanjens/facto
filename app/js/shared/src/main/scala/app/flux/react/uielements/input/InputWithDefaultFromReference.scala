package app.flux.react.uielements.input

import hydro.common.JsLoggingUtils.LogExceptionsCallback
import hydro.common.JsLoggingUtils.logExceptions
import hydro.flux.react.HydroReactComponent
import hydro.flux.react.uielements.input.InputBase
import japgolly.scalajs.react.Ref.ToScalaComponent
import japgolly.scalajs.react._
import japgolly.scalajs.react.internal.Box
import japgolly.scalajs.react.vdom._

import scala.collection.immutable.Seq
import scala.collection.mutable
import scala.concurrent.Future
import scala.reflect.ClassTag
import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue

/**
 * Wrapper component around a given input component that provides a dynamic default value for
 * that component.
 */
class InputWithDefaultFromReference[Value] private () extends HydroReactComponent.Stateless {

  // **************** API ****************//
  def forOption[DelegateRef <: InputBase.Reference[Value]](
      ref: Reference,
      defaultValueProxy: Option[() => InputBase.Proxy[Value]],
      startWithDefault: Boolean = false,
      directUserChangeOnly: Boolean = false,
      delegateRefFactory: () => DelegateRef,
  )(inputElementFactory: InputElementExtraProps[DelegateRef] => VdomElement): VdomElement = {
    ref.mutableRef
      .component(
        TypedProps(
          delegateRefFactory = delegateRefFactory,
          defaultValueProxy = defaultValueProxy,
          startWithDefault = startWithDefault,
          inputElementFactory = inputElementFactory,
          directUserChangeOnly = directUserChangeOnly,
        )
      )
      .vdomElement
  }

  def apply[DelegateRef <: InputBase.Reference[Value]](
      ref: Reference,
      defaultValueProxy: => InputBase.Proxy[Value],
      startWithDefault: Boolean = false,
      directUserChangeOnly: Boolean = false,
      delegateRefFactory: () => DelegateRef,
  )(inputElementFactory: InputElementExtraProps[DelegateRef] => VdomElement): VdomElement = {
    forOption(
      ref = ref,
      defaultValueProxy = Some(() => defaultValueProxy),
      startWithDefault = startWithDefault,
      delegateRefFactory = delegateRefFactory,
      directUserChangeOnly = directUserChangeOnly,
    )(inputElementFactory)
  }

  def ref(): Reference = new Reference(Ref.toScalaComponent(component))

  // **************** Public inner types ****************//
  case class InputElementExtraProps[DelegateRef <: InputBase.Reference[Value]](
      ref: DelegateRef,
      inputClasses: Seq[String],
  )

  final class Reference private[InputWithDefaultFromReference] (
      private[InputWithDefaultFromReference] val mutableRef: ThisMutableRef
  ) extends InputBase.Reference[Value] {
    override def apply() = {
      mutableRef.get.asCallback.runNow() flatMap { proxy =>
        val backend = proxy.backend
        proxy.props.defaultValueProxy match {
          case Some(_) => backend.implRef.get.asCallback.runNow() map (_.backend.delegateRef())
          case None    => backend.dummyRef.get.asCallback.runNow() map (_.backend.delegateRef())
        }
      } getOrElse InputBase.Proxy.nullObject()
    }
  }

  // **************** Implementation of HydroReactComponent methods ****************//
  override protected val statelessConfig = StatelessComponentConfig(
    backendConstructor = new Backend(_),
    componentName = "InputWithDefaultFromReferenceWrapper",
  )

  // **************** Implementation of HydroReactComponent types ****************//
  private type ThisCtorSummoner = CtorType.Summoner.Aux[Box[Props], Children.None, CtorType.Props]
  private type ThisMutableRef = ToScalaComponent[Props, State, Backend, ThisCtorSummoner#CT]

  protected type Props = TypedProps[_ <: InputBase.Reference[Value]]

  protected case class TypedProps[DelegateRef <: InputBase.Reference[Value]](
      delegateRefFactory: () => DelegateRef,
      defaultValueProxy: Option[() => InputBase.Proxy[Value]],
      startWithDefault: Boolean,
      inputElementFactory: InputElementExtraProps[DelegateRef] => VdomElement,
      directUserChangeOnly: Boolean,
  )

  protected final class Backend(val $ : BackendScope[Props, State]) extends BackendBase($) {
    val implRef = Impl.ref()
    val dummyRef = Dummy.ref()

    override def render(props: Props, state: State) = logExceptions {
      props.defaultValueProxy match {
        case Some(_) => implRef.component(props).vdomElement
        case None    => dummyRef.component(props).vdomElement
      }
    }
  }

  protected object Impl extends HydroReactComponent {

    def ref() = Ref.toScalaComponent(component)

    override protected val config = ComponentConfig(
      backendConstructor = new Backend(_),
      initialState = ConnectionState.connectedToDefault,
      componentName = "InputWithDefaultFromReferenceImpl",
    )

    override protected type Props = InputWithDefaultFromReference.this.Props
    override protected type State = ConnectionState

    protected final class Backend(val $ : BackendScope[Props, State])
        extends BackendBase($)
        with DidMount
        with WillUnmount {
      private var currentInputValue: Value = null.asInstanceOf[Value]
      private var currentDefaultValue: Value = null.asInstanceOf[Value]
      private[InputWithDefaultFromReference] lazy val delegateRef = $.props.runNow().delegateRefFactory()

      override def didMount(props: Props, state: State): Callback = LogExceptionsCallback {
        delegateRef().registerListener(InputValueListener)
        props.defaultValueProxy.get().registerListener(DefaultValueListener)

        currentDefaultValue = props.defaultValueProxy.get().valueOrDefault
        if (props.startWithDefault) {
          currentInputValue = delegateRef().setValue(currentDefaultValue)
          $.setState(ConnectionState(isConnected = currentDefaultValue == currentInputValue)).runNow()
          val callSucceeded = currentInputValue == currentDefaultValue

          if (!callSucceeded) {
            // Try again at a later time. This can happen if there are inputs dependent on each others value
            Future {
              currentInputValue = delegateRef().setValue(currentDefaultValue)
              $.setState(ConnectionState(isConnected = currentDefaultValue == currentInputValue)).runNow()
            }
          }
        } else {
          currentInputValue = delegateRef().valueOrDefault
          $.setState(ConnectionState(isConnected = currentDefaultValue == currentInputValue)).runNow()
        }
      }

      override def willUnmount(props: Props, state: State): Callback = LogExceptionsCallback {
        props.defaultValueProxy.get().deregisterListener(DefaultValueListener)
      }

      override def render(props: Props, state: State) = logExceptions {
        def renderInternal[DelegateRef <: InputBase.Reference[Value]](props: TypedProps[DelegateRef]) = {
          val inputClasses = if (state.isConnected) Seq("bound-until-change") else Seq()
          props.inputElementFactory(
            InputElementExtraProps(delegateRef.asInstanceOf[DelegateRef], inputClasses)
          )
        }
        renderInternal(props)
      }

      private object InputValueListener extends InputBase.Listener[Value] {
        override def onChange(newInputValue: Value, directUserChange: Boolean) = LogExceptionsCallback {
          currentInputValue = newInputValue

          $.setState(ConnectionState(isConnected = currentDefaultValue == newInputValue)).runNow()
        }
      }

      private object DefaultValueListener extends InputBase.Listener[Value] {
        override def onChange(newDefaultValue: Value, directUserChange: Boolean) = LogExceptionsCallback {
          currentDefaultValue = newDefaultValue

          val inputProxy = delegateRef()
          if (
            $.state
              .runNow()
              .isConnected && (directUserChange || ! $.props.runNow().directUserChangeOnly)
          ) {
            currentInputValue = inputProxy.setValue(newDefaultValue)
          }
          $.setState(ConnectionState(isConnected = newDefaultValue == currentInputValue)).runNow()
        }
      }
    }

    case class ConnectionState(isConnected: Boolean)
    object ConnectionState {
      val connectedToDefault = ConnectionState(true)
      val disconnected = ConnectionState(true)
    }
  }

  protected object Dummy extends HydroReactComponent.Stateless {

    def ref() = Ref.toScalaComponent(component)

    override protected val statelessConfig = StatelessComponentConfig(
      backendConstructor = new Backend(_),
      componentName = "DummyInputWithDefaultFromReference",
    )

    override protected type Props = InputWithDefaultFromReference.this.Props

    protected final class Backend(val $ : BackendScope[Props, State]) extends BackendBase($) {
      private[InputWithDefaultFromReference] lazy val delegateRef = $.props.runNow().delegateRefFactory()

      override def render(props: Props, state: State) = logExceptions {
        def renderInternal[DelegateRef <: InputBase.Reference[Value]](props: TypedProps[DelegateRef]) = {
          props.inputElementFactory(
            InputElementExtraProps(delegateRef.asInstanceOf[DelegateRef], inputClasses = Seq())
          )
        }
        renderInternal(props)
      }
    }
  }
}

object InputWithDefaultFromReference {
  private val typeToInstance: mutable.Map[Class[_], InputWithDefaultFromReference[_]] = mutable.Map()

  def forType[Value: ClassTag]: InputWithDefaultFromReference[Value] = {
    val clazz = implicitly[ClassTag[Value]].runtimeClass
    if (!(typeToInstance contains clazz)) {
      typeToInstance.put(clazz, new InputWithDefaultFromReference[Value]())
    }
    typeToInstance(clazz).asInstanceOf[InputWithDefaultFromReference[Value]]
  }
}
